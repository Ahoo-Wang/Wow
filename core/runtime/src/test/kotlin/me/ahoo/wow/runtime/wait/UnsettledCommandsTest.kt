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

package me.ahoo.wow.runtime.wait

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.binding.AddItems
import me.ahoo.wow.runtime.binding.CART
import me.ahoo.wow.runtime.binding.ORDER
import me.ahoo.wow.runtime.binding.Place
import me.ahoo.wow.runtime.binding.TENANT
import me.ahoo.wow.runtime.binding.cartModel
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.timer.TestClock
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * How long [UnsettledCommands] remembers a command (#11058): while an attempt of it runs or is in doubt, and no longer;
 * of those in doubt, the last ones, each for a time. What a retry is answered then is the tests' of the paths it comes
 * by.
 */
class UnsettledCommandsTest {
    private val model = cartModel()
    private val clock = TestClock()
    private val unsettled = UnsettledCommands(clock, capacity = 2, doubtTtl = TTL)

    private fun adding(
        request: String = "r-1",
        id: String = "c-1",
        ref: AggregateRef = CART.ref(TENANT, "alice"),
        item: String = "apple",
        assigned: Boolean = false,
    ) = Command(id, request, ref, AddItems(listOf(item)), assigned = assigned)

    private fun reached(command: Command<*>, hop: Hop = Hop.committed("shop")) =
        reachedResult(command, commandFunction(model, command), hop, 0)

    private fun failed(code: String): (Command<*>) -> Settlement = { Settlement(reached(it).failed(code, "failed")) }

    private fun ended(status: CommandResult.Status, hop: Hop = Hop.committed("shop")): (Command<*>) -> Settlement = {
        val error = ErrorInfo("shop.error", "error").takeIf { status == CommandResult.Status.REJECTED }
        Settlement(reached(it, hop).copyWith(status = status, error = error))
    }

    private suspend fun UnsettledCommands.attempt(command: Command<*>, end: suspend (Command<*>) -> Settlement) =
        remembering { _, sent, _, _ -> end(sent) }.route(model, command, null) { error("Not run here.") }

    private suspend fun UnsettledCommands.doubt(command: Command<*>) = attempt(command, failed(ResultCodes.UNKNOWN))

    @Test
    fun `a command is remembered while it runs, and no longer once it settled or surely failed`(): Unit = runBlocking {
        val ends = listOf(
            ended(CommandResult.Status.SUCCEEDED),
            ended(CommandResult.Status.REJECTED),
            ended(CommandResult.Status.REJECTED, Hop.accepted("shop")),
            failed(ResultCodes.BUSY),
            failed(ResultCodes.DECIDE_TIMEOUT),
            failed(ResultCodes.WAIT_TIMEOUT),
        )
        ends.forEach { end ->
            val command = adding()
            unsettled.attempt(command) {
                unsettled.admitted(command).assert().isEqualTo(command)
                end(it)
            }
            unsettled.admitted(command).assert().isNull()
        }
        unsettled.size.assert().isEqualTo(0)
    }

    @Test
    fun `a command whose outcome is not known is remembered, whatever left it so`(): Unit = runBlocking {
        val ends = listOf<(Command<*>) -> Settlement>(
            failed(ResultCodes.UNKNOWN),
            ended(CommandResult.Status.UNKNOWN),
            { error("The answer cannot be read.") },
        )
        ends.forEach { end ->
            val unsettled = UnsettledCommands()
            runCatching { unsettled.attempt(adding()) { end(it) } }
            unsettled.admitted(adding()).assert().isNotNull()
        }
        val sent = launch(start = CoroutineStart.UNDISPATCHED) {
            unsettled.attempt(adding()) { CompletableDeferred<Settlement>().await() }
        }
        sent.cancelAndJoin()
        unsettled.admitted(adding()).assert().isNotNull()
    }

    @Test
    fun `an attempt that did nothing says nothing of the one before it, one that settled does`(): Unit = runBlocking {
        unsettled.doubt(adding())
        unsettled.attempt(adding(), failed(ResultCodes.BUSY))
        unsettled.attempt(adding(), ended(CommandResult.Status.REJECTED, Hop.accepted("shop")))
        unsettled.admitted(adding()).assert().isNotNull()

        unsettled.attempt(adding(), ended(CommandResult.Status.SUCCEEDED))
        unsettled.size.assert().isEqualTo(0)
    }

    /** Rejected behind the first attempt, or before it: that one may commit still. */
    @Test
    fun `a command is remembered until the last of its attempts ended`(): Unit = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            unsettled.attempt(adding()) {
                gate.await()
                ended(CommandResult.Status.SUCCEEDED)(it)
            }
        }
        unsettled.attempt(adding(id = "c-2"), ended(CommandResult.Status.REJECTED))
        unsettled.admitted(adding()).assert().isNotNull()
        gate.complete(Unit)
        first.await()
        unsettled.size.assert().isEqualTo(0)
    }

    @Test
    fun `a retry gets the command as it was first admitted, under its own id and with its own wait`(): Unit =
        runBlocking {
            val chosen = adding(ref = CART.ref(TENANT, "new"), assigned = true)
            unsettled.doubt(chosen)
            val wait = WaitPlan.COMMITTED.within(3.seconds)
            val retry = adding(id = "c-2", ref = CART.unassigned(TENANT), item = "pear").copyWith(wait = wait)

            val admitted = unsettled.admitted(retry)

            admitted.assert().isEqualTo(chosen.copyWith(id = "c-2", wait = wait))
            // Sent again as admitted, it is an attempt of the same request, not one of its own.
            unsettled.doubt(admitted!!)
            unsettled.size.assert().isEqualTo(1)
            unsettled.admitted(retry)!!.body.items.assert().containsExactly("apple")
        }

    @Test
    fun `a retry that names the aggregate admission chose finds its command, one that names another does not`(): Unit =
        runBlocking {
            unsettled.doubt(adding(ref = CART.ref(TENANT, "new"), assigned = true))
            unsettled.admitted(adding(ref = CART.ref(TENANT, "new"))).assert().isNotNull()
            unsettled.admitted(adding(ref = CART.ref(TENANT, "other"))).assert().isNull()

            unsettled.doubt(adding("r-2"))
            unsettled.admitted(adding("r-2", ref = CART.unassigned(TENANT))).assert().isNull()
        }

    /** Commands a service made have no caller: everything else tells them apart, each part on its own. */
    @Test
    fun `a command that differs in any one part finds nothing, and takes no other's place`(): Unit = runBlocking {
        val unsettled = UnsettledCommands()
        val sent = adding().copyWith(
            scope = Scope("alice", "home"),
            causation = Causation("root", "shop.order/$TENANT/o-1@2"),
            operator = Operator("alice", TENANT),
        )
        unsettled.doubt(sent)
        val others = listOf<Command<*>>(
            sent.copyWith(requestId = "r-2"),
            sent.copyWith(ref = ORDER.ref(TENANT, "alice")),
            sent.copyWith(ref = CART.ref("globex", "alice")),
            sent.copyWith(ref = CART.ref(TENANT, "bob")),
            sent.copyWith(ref = CART.unassigned(TENANT)),
            sent.copyWith(scope = Scope("alice", "office")),
            sent.copyWith(causation = Causation("root", "shop.order/$TENANT/o-1@3")),
            sent.copyWith(operator = Operator("alice", "globex")),
            sent.copyWith(caller = Caller(TENANT, Scope("alice", "home"), subject = "alice")),
            Command(
                sent.id,
                sent.requestId,
                sent.ref,
                Place(listOf("apple")),
                scope = sent.scope,
                causation = sent.causation,
                operator = sent.operator,
            ),
        )
        others.forEach { unsettled.admitted(it).assert().describedAs(it.toString()).isNull() }
        others.forEach { unsettled.doubt(it) }
        unsettled.size.assert().isEqualTo(1 + others.size)
        others.forEach { unsettled.attempt(it, ended(CommandResult.Status.SUCCEEDED)) }
        unsettled.admitted(sent).assert().isEqualTo(sent)
    }

    @Test
    fun `one that settled after its outcome was in doubt counts no more toward the capacity`(): Unit = runBlocking {
        unsettled.doubt(adding("r-1"))
        unsettled.doubt(adding("r-2"))
        unsettled.attempt(adding("r-2"), ended(CommandResult.Status.SUCCEEDED))
        unsettled.doubt(adding("r-3"))
        (1..3).filter { unsettled.admitted(adding("r-$it")) != null }.assert().containsExactly(1, 3)
    }

    @Test
    fun `past its capacity it forgets the oldest in doubt, and says so, at most once a minute`(): Unit = runBlocking {
        LoggedEvents.of<UnsettledCommands>().use { logged ->
            (1..2).forEach { unsettled.doubt(adding("r-$it", item = "secret")) }
            logged.messages.assert().isEmpty()

            (3..4).forEach { unsettled.doubt(adding("r-$it", item = "secret")) }

            unsettled.size.assert().isEqualTo(2)
            (1..4).filter { unsettled.admitted(adding("r-$it")) != null }.assert().containsExactly(3, 4)
            val warned = logged.messages.single()
            warned.assert().contains("more than 2 commands", "forgotten 1 of them", "command c-1 (request r-1)")
            warned.assert().doesNotContain("secret")

            clock.advance(60.seconds)
            unsettled.doubt(adding("r-5"))
            logged.messages.last().assert().contains("forgotten 3 of them", "request r-3")
            logged.messages.assert().hasSize(2)
        }
    }

    @Test
    fun `one that is forgotten while it is tried again is remembered until that attempt ends`(): Unit = runBlocking {
        unsettled.doubt(adding("r-1"))
        unsettled.attempt(adding("r-1")) {
            (2..3).forEach { other -> unsettled.doubt(adding("r-$other")) }
            unsettled.admitted(adding("r-1")).assert().isNotNull()
            failed(ResultCodes.BUSY)(it)
        }
        unsettled.admitted(adding("r-1")).assert().isNull()
        unsettled.size.assert().isEqualTo(2)
    }

    @Test
    fun `one in doubt is forgotten once its doubt lapsed, without a word`(): Unit = runBlocking {
        LoggedEvents.of<UnsettledCommands>().use { logged ->
            unsettled.doubt(adding())
            clock.advance(TTL - 1.milliseconds)
            unsettled.admitted(adding()).assert().isNotNull()

            clock.advance(1.milliseconds)

            unsettled.admitted(adding()).assert().isNull()
            unsettled.size.assert().isEqualTo(0)
            // As one never sent before: the next attempt is remembered as it is admitted then, not as the first was.
            unsettled.attempt(adding(item = "pear")) {
                unsettled.admitted(adding())!!.body.items.assert().containsExactly("pear")
                ended(CommandResult.Status.SUCCEEDED)(it)
            }
            logged.messages.assert().isEmpty()
        }
    }

    @Test
    fun `a doubt lapses by the last attempt that left one`(): Unit = runBlocking {
        unsettled.doubt(adding())
        clock.advance(TTL / 2)
        unsettled.doubt(adding(id = "c-2"))
        clock.advance(TTL / 2)
        unsettled.admitted(adding()).assert().isNotNull()
        // An attempt that did nothing leaves no doubt of its own.
        unsettled.attempt(adding(id = "c-3"), failed(ResultCodes.BUSY))
        clock.advance(TTL / 2)
        unsettled.admitted(adding()).assert().isNull()
    }

    @Test
    fun `one that runs never lapses, whatever an attempt before it left in doubt`(): Unit = runBlocking {
        unsettled.attempt(adding("r-1")) {
            clock.advance(TTL * 2)
            unsettled.admitted(adding("r-1")).assert().isNotNull()
            ended(CommandResult.Status.SUCCEEDED)(it)
        }

        unsettled.doubt(adding("r-2"))
        unsettled.attempt(adding("r-2")) {
            clock.advance(TTL * 2)
            // Another command, and a retry, each meet the doubt that lapsed.
            unsettled.attempt(adding("r-3"), ended(CommandResult.Status.SUCCEEDED))
            repeat(2) { unsettled.admitted(adding("r-2")).assert().isNotNull() }
            failed(ResultCodes.BUSY)(it)
        }
        // The doubt lapsed meanwhile, and the attempt left none.
        unsettled.size.assert().isEqualTo(0)
    }

    @Test
    fun `the commands sent next clear those that lapsed, which count toward no capacity`(): Unit = runBlocking {
        LoggedEvents.of<UnsettledCommands>().use { logged ->
            (1..2).forEach { unsettled.doubt(adding("r-$it")) }
            clock.advance(TTL)
            unsettled.attempt(adding("r-3"), ended(CommandResult.Status.SUCCEEDED))
            unsettled.size.assert().isEqualTo(0)

            (4..5).forEach { unsettled.doubt(adding("r-$it")) }
            // They lapse while this one runs, which is in doubt then.
            unsettled.attempt(adding("r-6")) {
                clock.advance(TTL)
                failed(ResultCodes.UNKNOWN)(it)
            }
            unsettled.size.assert().isEqualTo(1)
            unsettled.admitted(adding("r-6")).assert().isNotNull()
            logged.messages.assert().isEmpty()
        }
    }

    /** The clock set back: the doubt that lapses first is behind another among those in doubt. */
    @Test
    fun `a doubt lapses in its own time, behind one that lapses later`(): Unit = runBlocking {
        listOf<suspend () -> Unit>(
            { unsettled.admitted(adding("r-2")).assert().isNull() },
            {
                unsettled.attempt(adding("r-2", item = "pear")) {
                    unsettled.admitted(adding("r-2"))!!.body.items.assert().containsExactly("pear")
                    ended(CommandResult.Status.SUCCEEDED)(it)
                }
            },
        ).forEach { meets ->
            unsettled.doubt(adding("r-1"))
            clock.advance(-TTL / 2)
            unsettled.doubt(adding("r-2"))
            clock.advance(TTL)
            meets()
            unsettled.admitted(adding("r-1")).assert().isNotNull()
            unsettled.size.assert().isEqualTo(1)
            unsettled.attempt(adding("r-1"), ended(CommandResult.Status.SUCCEEDED))
        }
    }

    @Test
    fun `while nothing is in doubt a command reads no clock, and none again once the doubts ended`(): Unit =
        runBlocking {
            val reads = AtomicInteger()
            val counting = object : Clock() {
                override fun millis(): Long = clock.millis().also { reads.incrementAndGet() }
                override fun instant(): Instant = Instant.ofEpochMilli(millis())
                override fun getZone(): ZoneId = ZoneOffset.UTC
                override fun withZone(zone: ZoneId): Clock = this
            }
            val unsettled = UnsettledCommands(counting)
            suspend fun readsOfAll(): Int {
                val before = reads.get()
                unsettled.attempt(adding("r-1"), ended(CommandResult.Status.SUCCEEDED))
                unsettled.attempt(adding("r-1"), failed(ResultCodes.BUSY))
                unsettled.attempt(adding("r-1")) {
                    unsettled.attempt(adding("r-1"), ended(CommandResult.Status.SUCCEEDED))
                    ended(CommandResult.Status.SUCCEEDED)(it)
                }
                return reads.get() - before
            }
            readsOfAll().assert().isEqualTo(0)

            unsettled.doubt(adding("r-2"))
            readsOfAll().assert().isGreaterThan(0)

            unsettled.attempt(adding("r-2"), ended(CommandResult.Status.SUCCEEDED))
            readsOfAll().assert().isEqualTo(0)
        }

    @Test
    fun `a command tried several times is remembered between two attempts, and not once it was given up`(): Unit =
        runBlocking {
            val command = adding()
            coroutineScope {
                unsettled.launchRetrying(command, this, EmptyCoroutineContext) {
                    repeat(2) {
                        unsettled.attempt(command, failed(ResultCodes.BUSY))
                        unsettled.admitted(command).assert().isNotNull()
                    }
                }
            }
            unsettled.size.assert().isEqualTo(0)
        }

    /** What is dispatched waits in [queued], as on a pool whose threads are all busy, until the test runs it. */
    private class HeldDispatcher : CoroutineDispatcher() {
        val queued = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) = queued.addLast(block)
    }

    @Test
    fun `a command answered at accepted is remembered before its execution started, until it ended`(): Unit =
        runBlocking {
            val coordinator = RemoteOwner.coordinatorOf("node-1", Executor(Kernel(InMemoryEventLog())))
            val held = HeldDispatcher()
            val accepting = adding().copyWith(wait = WaitPlan.ACCEPTED)

            coordinator.accept(model, accepting, CoroutineScope(held)).hop.assert().isEqualTo(Hop.accepted("shop"))

            // Its sender may send it again as soon as it has that answer; the execution waits for its thread still.
            held.queued.assert().hasSize(1)
            coordinator.unsettled.admitted(accepting.copyWith(id = "c-2")).assert().isNotNull()
            eventually {
                held.queued.removeFirstOrNull()?.run()
                coordinator.unsettled.size == 0
            }
            coordinator.execute(model, adding().copyWith(wait = WaitPlan.COMMITTED.within(20.seconds)))
                .duplicate.assert().isTrue()
            coordinator.close()
        }

    @Test
    fun `a command whose execution can never start is forgotten`(): Unit = runBlocking {
        val coordinator = RemoteOwner.coordinatorOf("node-1", Executor(Kernel(InMemoryEventLog())))
        val accepting = adding().copyWith(wait = WaitPlan.ACCEPTED)

        // The node stopped before it was launched, and while it waited for its thread.
        coordinator.accept(model, accepting, CoroutineScope(Job().apply { cancel() }))
        coordinator.unsettled.size.assert().isEqualTo(0)
        val held = HeldDispatcher()
        val stopping = CoroutineScope(held)
        coordinator.accept(model, accepting, stopping)
        stopping.cancel()
        while (held.queued.isNotEmpty()) held.queued.removeFirst().run()
        coordinator.unsettled.size.assert().isEqualTo(0)

        val refusing = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) = error("No thread is left.")
        }
        runCatching { coordinator.accept(model, accepting, CoroutineScope(refusing)) }
            .exceptionOrNull().assert().isNotNull()
        coordinator.unsettled.size.assert().isEqualTo(0)
        coordinator.close()
    }

    /** Eight lanes at once, over seven requests that end in every way. */
    private suspend fun UnsettledCommands.storm() = withContext(Dispatchers.Default) {
        val ends = listOf(
            failed(ResultCodes.UNKNOWN),
            failed(ResultCodes.BUSY),
            ended(CommandResult.Status.SUCCEEDED),
        )
        repeat(8) { lane ->
            launch {
                repeat(20_000) { turn ->
                    val command = adding("r-${turn % 7}")
                    attempt(command) {
                        // More than once: what another lane forgets may be this one's a moment later.
                        repeat(20) { checkNotNull(admitted(command)) { "An attempt that runs is not remembered." } }
                        ends[(turn + lane) % ends.size](it)
                    }
                }
            }
        }
    }

    private suspend fun UnsettledCommands.settleTheStorm() =
        (0 until 7).forEach { attempt(adding("r-$it"), ended(CommandResult.Status.SUCCEEDED)) }

    /**
     * Certain however the attempts interleave: an attempt finds its own command while it runs, forgotten beside it or
     * not, and once every request settled last, none is left.
     */
    @Test
    fun `attempts ending at once, past the capacity, never lose one that runs, and leave nothing`(): Unit =
        runBlocking {
            val unsettled = UnsettledCommands(capacity = 2)
            unsettled.storm()
            unsettled.settleTheStorm()
            unsettled.size.assert().isEqualTo(0)
        }

    /** Certain as above: a doubt that lapses beside an attempt that runs is no more than one that is forgotten there. */
    @Test
    fun `attempts ending at once while doubts lapse never lose one that runs, and leave nothing`(): Unit =
        runBlocking {
            val unsettled = UnsettledCommands(capacity = 16, doubtTtl = 1.milliseconds)
            unsettled.storm()
            unsettled.settleTheStorm()
            unsettled.size.assert().isEqualTo(0)
        }

    /**
     * Certain too: seven requests in doubt and the eight attempts that end never pass this capacity, so the oldest is
     * forgotten only if one that settled is counted still.
     */
    @Test
    fun `attempts ending at once within the capacity push nothing out`(): Unit = runBlocking {
        val unsettled = UnsettledCommands(capacity = 16)
        unsettled.doubt(adding("r-old"))
        unsettled.storm()
        unsettled.settleTheStorm()
        unsettled.admitted(adding("r-old")).assert().isNotNull()
        unsettled.size.assert().isEqualTo(1)
    }

    @Test
    fun `commands that settle leave nothing in a coordinator`(): Unit = runBlocking {
        val coordinator = RemoteOwner.coordinatorOf("node-1", Executor(Kernel(InMemoryEventLog())))
        repeat(3) { coordinator.forward(model, adding("r-$it", id = "c-$it"), null).failed.assert().isFalse() }
        val waited = adding("r-3", id = "c-3").copyWith(wait = WaitPlan.COMMITTED.within(20.seconds))
        coordinator.execute(model, waited).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        coordinator.join()
        coordinator.unsettled.size.assert().isEqualTo(0)
    }

    private companion object {
        val TTL = 5.minutes
    }
}
