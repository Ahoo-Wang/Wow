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
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.SourceCommitConflictException
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.CommittedRequests
import me.ahoo.wow.runtime.admission.CreationIds
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.binding.AddItems
import me.ahoo.wow.runtime.binding.CART
import me.ahoo.wow.runtime.binding.SHOP
import me.ahoo.wow.runtime.binding.SHOP_SERVICE
import me.ahoo.wow.runtime.binding.TENANT
import me.ahoo.wow.runtime.binding.cartModel
import me.ahoo.wow.runtime.node.TriggerStatus
import me.ahoo.wow.runtime.subscription.RuntimeFailures
import me.ahoo.wow.runtime.wait.LocalSignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.subscription.FailureClass
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.minutes

/**
 * A timer whose target holds its request from another source commit parks at its first attempt: no retry changes what the
 * target holds. The reason an operator reads names the two commits, and nothing the command holds.
 */
class TimerRunnerSourceConflictTest : TimerRunnerFixtures() {
    private val parkedId = SubscriptionId(SHOP, TimerOptions.PARKED_SUBSCRIPTION)

    /** Each call of the log that is a round trip of a durable one, by its name. */
    private class Trips(private val delegate: EventLog) : EventLog by delegate {
        val made = ArrayList<String>()

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            made += "append"
            return delegate.append(stream, transport)
        }

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int) =
            delegate.read(ref, fromVersion, toVersion).also { made += "read" }

        override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int) =
            delegate.readTail(ref, fromVersion, earlier).also { made += "readTail" }

        override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? {
            made += "findByRequestId"
            return delegate.findByRequestId(ref, requestId)
        }

        override suspend fun voidRequest(ref: AggregateRef, requestId: String, sourceAppendId: String?): RequestLookup {
            made += "voidRequest"
            return delegate.voidRequest(ref, requestId, sourceAppendId)
        }

        /** What [block] calls. */
        suspend fun of(block: suspend () -> Unit): List<String> {
            made.clear()
            block()
            return made.toList()
        }
    }

    private val memory = InMemoryEventLog()
    private val log = Trips(memory)
    private val registry = WaitRegistry()

    /** Made once its test has set [loopContext]: a command run on a thread of its own leaves virtual time waiting. */
    private val coordinator by lazy {
        WaitCoordinator(
            Executor(Kernel(log)),
            registry,
            SubscriptionDirectory.NONE,
            LocalSignalSender("node-1", registry),
            Origin(SHOP_SERVICE, "node-1"),
            WaitOptions(),
            executionContext = loopContext,
        )
    }
    private val sending by lazy {
        ContextTimerFirer(
            listOf(cartModel()),
            coordinator,
            admissionOf(CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(log))),
        )
    }

    /** A due timer of the cart [id], under [key], that adds `s3cret-item` to it. */
    private fun adding(id: String, key: String = "add-$id") = Timer(
        id = "${order("o-1")}#$key@1",
        owner = order("o-1"),
        key = key,
        version = 1,
        partition = 0,
        rule = ScheduleRule.At(clock.millis()),
        dueAt = clock.millis(),
        target = CART.ref(TENANT, id),
        commandType = "$CART.AddItems",
        body = """{"items":["s3cret-item"]}""",
        sourceRequestId = "req-$key",
        sourceAppendId = SENT,
        headers = mapOf("app_id" to "hidden-app"),
    )

    private fun sendingRunner(): TimerRunner =
        TimerRunner(
            SHOP,
            store,
            ledger,
            sending,
            loop(maxAttempts = 10),
            RuntimeFailures.DEFAULT
        ).also { runners += it }

    private suspend fun parked(id: String): ParkedAggregate? = ledger.parked(parkedId, CART.ref(TENANT, id))

    private fun conflict(stored: String?) = SourceCommitConflictException(order("o-1"), "r-1", SENT, stored)

    @Test
    fun `a timer whose target holds its request from another source parks at once, and every other timer goes on`() =
        runTimerTest {
            val held = adding("held")
            val unnamed = adding("unnamed")
            val free = adding("free")
            memory.voidRequest(held.target, held.requestId, STORED)
            memory.voidRequest(unnamed.target, unnamed.requestId, null)
            listOf(held, unnamed, free).forEach { store.put(it).assert().isTrue() }

            sendingRunner().startPartition(0)
            awaitUntil { listOf(held, unnamed).all { status(it.key).status == TimerStatus.PARKED } }
            awaitUntil { status(free.key).status == TimerStatus.FIRED }

            listOf(held, unnamed).forEach { status(it.key).attempts.assert().describedAs(it.key).isEqualTo(1) }
            status(free.key).outcome.assert().isEqualTo(TimerOutcomes.COMMITTED)
            memory.read(free.target).toList().single().sourceAppendId.assert().isEqualTo(SENT)
            listOf(held, unnamed).forEach { memory.read(it.target).toList().assert().isEmpty() }

            checkNotNull(parked("held")).reason.assert()
                .contains(SourceCommitConflictException::class.java.name, "'$SENT'", "'$STORED'")
            checkNotNull(parked("unnamed")).reason.assert()
                .contains("'$SENT'", "with no source commit id stored")
            listOf("held", "unnamed").forEach {
                parked(it)!!.reason.assert().doesNotContain("s3cret-item").doesNotContain("hidden-app")
            }
            // Parked, it is not sent again however long it waits.
            clock.advance(10.minutes)
            advanceRounds(3)
            status(held.key).attempts.assert().isEqualTo(1)
        }

    @Test
    fun `an operator's retry of the same firing parks again, and a skip cancels the whole schedule`() = runTimerTest {
        answers["pay"] = conflict(STORED)
        store.put(timer("pay"))
        val runner = runner(loop = loop(maxAttempts = 10))
        runner.startPartition(0)
        awaitUntil { status("pay").status == TimerStatus.PARKED }
        awaitUntil { ledger.parked(parkedId, order("o-1")) != null }
        fired.size.assert().isEqualTo(1)

        runner.retry(order("o-1"), parkingId = null).assert().isEqualTo(1)
        awaitUntil { fired.size == 2 && status("pay").status == TimerStatus.PARKED }
        status("pay").attempts.assert().isEqualTo(1)
        awaitUntil { ledger.parked(parkedId, order("o-1")) != null }

        runner.skip(order("o-1")).assert().isEqualTo(1)
        status("pay").status.assert().isEqualTo(TimerStatus.CANCELLED)
        fired.size.assert().isEqualTo(2)
    }

    /** A manual fire may run on a node that does not own the partition, whose owner parks the timer by its own attempt. */
    @Test
    fun `a manual fire that conflicts answers why and puts the timer back, which its own first attempt then parks`() =
        runTimerTest {
            answers["pay"] = conflict(STORED)
            store.put(timer("pay", dueIn = 5.minutes))
            val runner = runner(loop = loop(maxAttempts = 10))
            runner.startPartition(0)

            val answer = runner.fireNow(order("o-1"), "pay")

            answer.status.assert().isEqualTo(TriggerStatus.FAILED)
            answer.reason.assert().contains("'$SENT'", "'$STORED'")
            status("pay").run { Triple(status, slot, attempts) }.assert().isEqualTo(Triple(TimerStatus.PENDING, 1L, 0))
            ledger.parked(parkedId, order("o-1")).assert().isNull()

            clock.advance(5.minutes)
            awaitUntil { status("pay").status == TimerStatus.PARKED }
            status("pay").attempts.assert().isEqualTo(1)
            fired.size.assert().isEqualTo(2)
        }

    @Test
    fun `a conflict is unrecoverable, and its reason names a source only where it is a name`() {
        val failures = RuntimeFailures.DEFAULT
        failures.classify(conflict(STORED), null).assert().isEqualTo(FailureClass.UNRECOVERABLE)
        failures.reasonOf(conflict(STORED)).assert().endsWith(
            ": sent from source commit '$SENT' but its target holds the request id from source commit '$STORED'",
        )
        failures.reasonOf(conflict(null)).assert().endsWith(
            ": sent from source commit '$SENT' but its target holds the request id with no source commit id stored",
        )
        // A producer writes the record of a topic: what is no id is never quoted.
        failures.reasonOf(conflict("alice@example.com, paid 12")).assert()
            .contains("'$SENT'", "whose id is no name").doesNotContain("alice")
        // Described, its own message stays out of the log, as its fields are not the log's to keep.
        failures.forLog(
            conflict("alice@example.com")
        ).assert().isNotInstanceOf(SourceCommitConflictException::class.java)
    }

    /** What the source costs: one id derived, and no call of the log that a command of no source does not make. */
    @Test
    fun `a firing derives its request id once, and its source costs no round trip, committed or sent again`(): Unit =
        runBlocking {
            fun plain(id: String) = Command(
                id = "c-$id",
                requestId = "r-$id",
                ref = CART.ref(TENANT, id),
                body = AddItems(listOf("apple")),
                causation = Causation("root", "shop.order/$TENANT/o-1@1"),
            )
            val timer = adding("sourced")
            val unsourced = plain("plain")

            val committed = log.of { sending.fire(timer).assert().isEqualTo(TimerOutcomes.COMMITTED) }
            committed.assert().isEqualTo(log.of { coordinator.forward(cartModel(), unsourced, null) })
            val again = log.of { sending.fire(timer).assert().isEqualTo(TimerOutcomes.DUPLICATE) }
            again.assert().isEqualTo(log.of { coordinator.forward(cartModel(), unsourced, null) })

            // One text, read by its command's id, its request id and its stream: the one the timer derived.
            val stream = memory.read(timer.target).toList().single()
            stream.requestId.assert().isSameAs(timer.requestId)
            stream.commandId.assert().isSameAs(timer.requestId)
        }

    private companion object {
        const val SENT = "019a00d8-cc18-7c5e-9b3a-4f1d2e6a8c07"
        const val STORED = "019a00d8-ce80-7c5e-9b3a-4f1d2e6a8c07"
    }
}
