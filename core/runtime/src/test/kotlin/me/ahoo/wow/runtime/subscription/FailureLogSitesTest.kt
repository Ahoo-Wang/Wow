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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.cluster.AcquisitionGate
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.PartitionOwnership
import me.ahoo.wow.runtime.cluster.runPast
import me.ahoo.wow.runtime.cluster.topicGroup
import me.ahoo.wow.runtime.command.CommandIntake
import me.ahoo.wow.runtime.command.MessageEntries
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.ledger.SkipLedger
import me.ahoo.wow.runtime.ledger.UnreplayableHistoryException
import me.ahoo.wow.runtime.node.ScheduleOps
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.runInstances
import me.ahoo.wow.runtime.sink.SinkMarks
import me.ahoo.wow.runtime.sink.SinkSubscription
import me.ahoo.wow.runtime.source.TopicEntries
import me.ahoo.wow.runtime.source.TopicIncarnations
import me.ahoo.wow.runtime.state.SharedStates
import me.ahoo.wow.runtime.wait.AcceptedCommands
import me.ahoo.wow.runtime.wait.LocalExecution
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.runtime.wait.reachedResult
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.sink.CommitMark
import me.ahoo.wow.spi.sink.MarkingSink
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.subscription.FailureClass
import me.ahoo.wow.spi.subscription.FailureDescriber
import me.ahoo.wow.spi.subscription.FailureDescription
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Everything logged until now, each line followed by its whole throwable: causes and suppressed ones too. */
internal fun LoggedEvents.text(): String = events.joinToString("\n") { event ->
    event.formattedMessage + "\n" + event.throwableProxy?.let(ThrowableProxyUtil::asString).orEmpty()
}

/**
 * Where the runtime logs a failure, one a describer knows is logged without its messages, which may quote a value, and
 * a handler's own with them: a subscription's park and repark, its pauses and backpressure, its undecodable entries, the
 * background work's skips, a node's own execution of a command and the shared states it takes, waits, sinks' marks,
 * topics, manual jobs and leases.
 */
class FailureLogSitesTest {
    data class Amount(val amount: Int)

    private fun quoting(secret: String): RuntimeException =
        runCatching { WowJson.mapper.readValue("""{"amount":"$secret"}""", Amount::class.java) }
            .exceptionOrNull() as RuntimeException

    private val own = "java.lang.IllegalStateException: the carrier is closed"

    @Test
    fun `a park and a failed retry log a described failure by its reason, and a handler's own with its message`(): Unit =
        runBlocking {
            val secret = "SECRETPARK1"
            var failure: RuntimeException = quoting(secret)
            val log = InMemoryEventLog(partitions = 1)
            val appender = Appender(log)
            val ledger = InMemoryFailureLedger()
            val runtime = SubscriptionRuntime(
                testGroup("group"),
                log,
                RecordingCheckpoints(),
                ledger,
                listOf(Subscription("parking", SubscriptionFilter("shop")) { throw failure }),
                testOptions(maxAttempts = 1),
            )
            LoggedEvents.of("me.ahoo.wow.runtime.subscription").use { logged ->
                appender.append("x")
                runtime.start(setOf(0))
                eventually { ledger.parked(SubscriptionId("shop", "parking"), cart("x")) != null }
                runtime.retry("parking", cart("x")).assert().isEqualTo(RetryOutcome.PARKED)
                logged.text().assert().contains("parks ", "keeps ", "MismatchedInputException", "cannot read 'amount'")
                    .doesNotContain(secret)

                failure = IllegalStateException("the carrier is closed")
                runtime.retry("parking", cart("x")).assert().isEqualTo(RetryOutcome.PARKED)
                logged.text().assert().contains(own)
            }
            runtime.stop()
        }

    @Test
    fun `a pause and what keeps it log a described failure by its reason, and a handler's own with its message`() {
        val secret = "SECRETPAUSE2"
        val pause = PartitionPause(
            testGroup("group"),
            "projection",
            0,
            SystemicFailureOptions(),
            Clock.systemUTC(),
        )
        LoggedEvents.of<PartitionPause>().use { logged ->
            pause.failedPreparation(quoting(secret))
            pause.state!!.reason.assert().startsWith("sink preparation failed: ").doesNotContain(secret)
                .contains("MismatchedInputException")
            pause.failedPreparation(quoting(secret))
            pause.failed(cart("a"), FailureClass.SYSTEMIC, quoting(secret), probing = true).assert().isTrue()
            pause.failed(cart("a"), FailureClass.UNRECOVERABLE, quoting(secret), probing = true).assert().isTrue()
            logged.text().assert().contains("pauses partition", "keeps partition", "MismatchedInputException")
                .doesNotContain(secret)
            pause.prepared()

            pause.failed(cart("a"), FailureClass.UNRECOVERABLE, quoting(secret), probing = false).assert().isFalse()
            pause.failed(cart("a"), FailureClass.BACKPRESSURE, quoting(secret), probing = false).assert().isFalse()
            pause.failed(
                cart("a"),
                FailureClass.SYSTEMIC,
                IllegalStateException("the carrier is closed"),
                probing = false
            )
                .assert().isTrue()
            logged.text().assert().contains(own).doesNotContain(secret)
            pause.state!!.reason.assert().doesNotContain("the carrier is closed")
        }
    }

    @Test
    fun `an undecodable log entry is logged without what its codec quotes`(): Unit = runBlocking {
        val secret = "SECRETENTRY3"
        val log = InMemoryEventLog(partitions = 1)
        val stream = EventStreamRecord(
            ref = cart("a"),
            version = 1,
            commandId = "c-1",
            requestId = "r-1",
            commandType = "shop.cart.Act",
            commitTime = 0L,
            events = listOf(EventRecord(ADDED, 1, "{}")),
            scope = Scope.NONE,
        )
        log.append(stream, transport = secret.toByteArray())
        LoggedEvents.of("me.ahoo.wow.runtime.subscription").use { logged ->
            val entry = LogSource(log).tail(0, ReadPosition.First.of()).take(1).toList().single()
            UndecodableMessage.isUndecodable(entry).assert().isTrue()
            logged.text().assert().contains("Parking", "cannot be decoded by this version").doesNotContain(secret)
        }
    }

    @Test
    fun `an undecodable record of a topic is logged without what its codec quotes, parked or passed over`(): Unit =
        runBlocking {
            val secret = "SECRETTOPIC4"
            val topics = InMemoryTopics(1)
            val states = "wow.shop.cart.state"
            val commands = "wow.shop.commands"
            val state = """{"format":1,"kind":"state-event","payload":"$secret"}""".toByteArray()
            listOf(cart("a").toString(), "not a ref").forEach { key ->
                topics.send(states, TopicMessage.of(key, state, partition = 0))
                topics.send(commands, TopicMessage.of(key, secret.toByteArray(), partition = 0))
            }
            LoggedEvents.of("me.ahoo.wow.runtime").use { logged ->
                TopicEntries(states, topics, 1).tail(0, ReadPosition.First.of()).take(2).toList()
                MessageEntries.commands(commands, topics, 1).tail(0, ReadPosition.First.of()).take(2).toList()
                logged.messages.count { it.startsWith("Parking ") }.assert().isEqualTo(2)
                logged.messages.count { it.startsWith("Passing over ") }.assert().isEqualTo(2)
                logged.text().assert().contains("holds no state event", "StreamReadException").doesNotContain(secret)
            }
        }

    @Test
    fun `a skipped aggregate and its failed retry are logged by the reason, a sourcing function's own with its message`():
        Unit = runBlocking {
        val secret = "SECRETSKIP5"
        val ref = cart("a")
        val ledger = InMemoryFailureLedger()
        val skips = MaintenanceSkips("shop", Work.ACCESS_WALK, { SkipLedger(ledger, 1) })
        val described = UnreplayableHistoryException(ref, quoting(secret))
        described.message.assert().isEqualTo("The history of $ref did not replay.")
        LoggedEvents.of<MaintenanceSkips>().use { logged ->
            skips.attempt(ref) { throw described }.assert().isFalse()
            skips.retry(ref, parkingId = null) { throw described }.assert().isEqualTo(RetryOutcome.PARKED)
            logged.text().assert().contains("skipped ", "failed again", "cannot read 'amount'").doesNotContain(secret)

            val sourcing = UnreplayableHistoryException(ref, IllegalStateException("the carrier is closed"))
            skips.retry(ref, parkingId = null) { throw sourcing }.assert().isEqualTo(RetryOutcome.PARKED)
            logged.text().assert().contains(own)
        }
    }

    @Test
    fun `a node's own execution logs a store's failure by its reason, suppressed ones too, and a decide function's own`():
        Unit = runBlocking {
        val model = aggregate<Any>("shop", "order") {
            initial { Any() }
            decide<Amount>(Creation.ALLOWED) { _, _ -> Decision.NoOp }
        }
        val command = Command("c-1", "r-1", model.type.ref("t", "o-1"), Amount(1))

        suspend fun logOf(executor: Executor): String = LoggedEvents.of<WaitCoordinator>().use { logged ->
            LocalExecution(executor, mockk(), Observer.NONE, Clock.systemUTC()) { Origin("shop", "node-1") }
                .execute(model, command, null)
            logged.text()
        }

        fun failing(failure: Throwable) = mockk<Executor> { coEvery { execute(any(), any(), any()) } throws failure }

        val secret = "SECRETEXECUTION6"
        val suppressing = UnsupportedOperationException("evolving $secret").apply { addSuppressed(quoting(secret)) }
        logOf(failing(StorageUnavailableException("No answer for $secret.", quoting(secret)))).assert()
            .contains("a store is unavailable", "MismatchedInputException").doesNotContain(secret)
        logOf(failing(suppressing)).assert()
            .contains("its handling threw", "UnsupportedOperationException", "MismatchedInputException")
            .doesNotContain(secret)
        val unknown = mockk<Executor> {
            coEvery { execute(any(), any(), any()) } returns CommandOutcome.Unknown(quoting(secret))
        }
        logOf(unknown).assert().contains("committed is unknown", "MismatchedInputException").doesNotContain(secret)
        logOf(failing(UnsupportedOperationException("the carrier is closed"))).assert()
            .contains("the carrier is closed")
    }

    class Order(val id: String)

    data class Counted(val amount: Int)

    @Test
    fun `a shared state the executor cannot take, before the append or once it committed, is logged by the reason`(): Unit =
        runBlocking {
            val secret = "SECRETVIEW16"
            val model = aggregate<Order>("shop", "order") {
                initial { Order(it.id) }
                decide<Amount>(Creation.ALLOWED) { _, command -> Decision.events(Counted(command.amount)) }
                evolve<Counted> { }
            }
            val views = mockk<SharedStates>(relaxUnitFun = true) {
                every { expect(any(), any(), any()) } throws quoting(secret)
                every { recordCommitted(any(), any(), any()) } throws quoting(secret)
            }
            val executor = Executor(Kernel(InMemoryEventLog()), views = views)
            LoggedEvents.of<Executor>().use { logged ->
                // The command commits all the same: its consumers rebuild the state.
                executor.execute(model, Command("c-1", "r-1", model.type.ref("t", "o-1"), Amount(1)))
                    .assert().isInstanceOf(CommandOutcome.Committed::class.java)
                logged.events.map { it.level }.assert().containsExactly(Level.WARN, Level.WARN)
                logged.messages.forEach { message ->
                    message.assert().startsWith("Failed to take the shared state of ")
                        .contains("cannot read 'amount'", "skipping it")
                }
                logged.text().assert().contains("MismatchedInputException").doesNotContain(secret)
            }
        }

    @Test
    fun `an entry that meets backpressure is logged by the reason of what pushed back`(): Unit = runBlocking {
        val secret = "SECRETBUSY7"
        val log = InMemoryEventLog(partitions = 1)
        val attempts = AtomicInteger()
        val handled = AtomicInteger()
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            log,
            RecordingCheckpoints(),
            InMemoryFailureLedger(),
            listOf(
                Subscription("pushed", SubscriptionFilter("shop")) {
                    if (attempts.incrementAndGet() == 1) {
                        throw StorageBusyException("No room for $secret.", quoting(secret))
                    }
                    handled.incrementAndGet()
                },
            ),
            testOptions(),
        )
        LoggedEvents.of("me.ahoo.wow.runtime.subscription").use { logged ->
            Appender(log).append("x")
            runtime.start(setOf(0))
            eventually { handled.get() == 1 }
            logged.text().assert().contains("met backpressure at", "StorageBusyException", "cannot read 'amount'")
                .doesNotContain(secret)
        }
        runtime.stop()
    }

    /** A client's exception, whose message quotes what was sent to it: the application describes it, Wow does not. */
    private class CarrierException(message: String) : IllegalStateException(message)

    private enum class CarrierPhrase { THE_CARRIER_REFUSED_IT }

    private val describing = RuntimeFailures.of(
        describers = listOf(
            FailureDescriber { failure ->
                val refused = FailureDescription.phrase(CarrierPhrase.THE_CARRIER_REFUSED_IT)
                if (failure is CarrierException) FailureDescription.of(refused) else null
            },
        ),
    )

    private val origin = Origin("shop", "node-1")

    /** An entry whose wait expects [hop] next, carrying [message]. */
    private fun waiting(hop: Hop, message: Any? = null) = SourcedEntry(
        LogPosition(0, 1),
        EventStreamRecord(
            ref = cart("a"),
            version = 1,
            commandId = "c-1",
            requestId = "r-1",
            commandType = "shop.cart.Act",
            commitTime = 0L,
            events = listOf(EventRecord(ADDED, 1, "{}")),
            scope = Scope.NONE,
            appendId = "append-1",
        ),
        Transport(WaitContext("w-1", origin, listOf(hop), Long.MAX_VALUE)),
        message = message,
    )

    @Test
    fun `a wait's failures are logged by the application's describers, as the worker's are`(): Unit = runBlocking {
        val secret = "SECRETHOPS8"
        val refused = CarrierException("No delivery to $secret.")
        val refusing = SignalSender { _, _, _ -> throw refused }
        val waited = Subscription("sending", SubscriptionFilter("shop")) { }
        val told = Subscription.messages(
            "telling",
            "shop",
            parked = { _, _ -> throw refused },
            held = { throw refused }
        ) {
            HandledEntry.NOTHING
        }
        LoggedEvents.of<SubscriptionWorker>().use { logged ->
            WaitHops(waited, refusing, Clock.systemUTC(), describing)
                .signal(waiting(Hop.handled("sending")), Result.failure(refused))
            val telling = WaitHops(told, refusing, Clock.systemUTC(), describing)
            telling.parked(waiting(Hop.committed()), refused)
            telling.signal(waiting(Hop.committed()), Result.failure(refused), parked = true)
            logged.text().assert().contains(
                "Wait w-1 fails",
                "Failed to signal wait w-1",
                "Failed to tell telling of the park",
                "held behind its park",
                "the carrier refused it",
            ).doesNotContain(secret)
            // The built-in describers alone do not know it: a handler's own keeps its message.
            WaitHops(waited, refusing, Clock.systemUTC())
                .signal(waiting(Hop.handled("sending")), Result.success(HandledEntry.NOTHING))
            logged.text().assert().contains(secret)
        }
    }

    @Test
    fun `the command intake logs a parked command's failure by the application's describers, its context's by default`():
        Unit = runBlocking {
        val secret = "SECRETINTAKE9"
        val refused = CarrierException("No delivery to $secret.")
        val model = aggregate<Any>("shop", "order") {
            initial { Any() }
            decide<Amount>(Creation.ALLOWED) { _, _ -> Decision.NoOp }
        }
        val wire = ClusterCodec.wire(model, Command("c-1", "r-1", model.type.ref("t", "o-1"), Amount(1)))
        val topics = InMemoryTopics(1)

        fun coordinator(accepted: AcceptedCommands) = WaitCoordinator(
            Executor(Kernel(InMemoryEventLog())),
            WaitRegistry(),
            SubscriptionDirectory.NONE,
            SignalSender { _, _, _ -> },
            origin,
            accepted = accepted,
        )

        fun intake(coordinator: WaitCoordinator, classification: FailureClassification? = null) = CommandIntake(
            "shop",
            listOf(model),
            coordinator,
            SourceTopics(topics, "", topics, intake = true),
            admissionOf(),
            classification = classification,
        )
        val intakes = listOf(
            intake(coordinator(AcceptedCommands("shop", { null }, describing))),
            intake(coordinator(AcceptedCommands("shop", { null })), describing),
        )
        for (intake in intakes) {
            LoggedEvents.of<CommandIntake>().use { logged ->
                checkNotNull(intake.subscription.parked)(waiting(Hop.committed("shop"), wire), refused)
                logged.text().assert().contains("parked the command c-1", "the carrier refused it")
                    .doesNotContain(secret)
            }
        }
    }

    @Test
    fun `a wait signal the node could not send is logged by the reason`(): Unit = runBlocking {
        val secret = "SECRETSIGNAL10"
        val coordinator = WaitCoordinator(
            Executor(Kernel(InMemoryEventLog())),
            WaitRegistry(),
            SubscriptionDirectory.NONE,
            SignalSender { _, _, _ -> throw quoting(secret) },
            origin,
        )
        val command = Command("c-1", "r-1", cart("a"), Amount(1))
        val function = FunctionInfo(FunctionKind.COMMAND, "shop", "cart", "Act")
        val wait = WaitContext("w-1", origin, listOf(Hop.committed("shop")), Long.MAX_VALUE)
        LoggedEvents.of<WaitCoordinator>().use { logged ->
            coordinator.signal(wait, reachedResult(command, function, Hop.committed("shop"), 0))
            logged.text().assert().contains("Failed to signal wait w-1 at", "cannot read 'amount'")
                .doesNotContain(secret)
        }
    }

    @Test
    fun `a sink's mark that cannot be read is logged by the reason, and one no describer knows with its message`(): Unit =
        runBlocking {
            val secret = "SECRETMARK11"

            suspend fun logOf(failure: Exception): String = LoggedEvents.of<SinkSubscription>().use { logged ->
                val asked = AtomicInteger()
                val sink = object : MarkingSink {
                    override val remedy: String = "Clear it."

                    override suspend fun mark(mark: CommitMark) = Unit

                    override suspend fun markIn(partition: Int): CommitMark? =
                        if (asked.incrementAndGet() <= 2) throw failure else null

                    override suspend fun write(records: List<StateEventRecord>) = Unit
                }
                val retry = RetryPolicy(initialBackoff = 1.milliseconds, maxBackoff = 1.milliseconds)
                SinkMarks("store", sink).await(0, retry).assert().isNull()
                logged.text()
            }

            logOf(quoting(secret)).assert()
                .contains("cannot be read (partition 0)", "still cannot be read", "cannot read 'amount'")
                .doesNotContain(secret)
            logOf(IllegalStateException("the disk is full.")).assert()
                .contains("(partition 0): the disk is full. It asks", "still cannot be read")
        }

    @Test
    fun `an incarnation that cannot be read at the start is logged by the reason`(): Unit = runBlocking {
        val secret = "SECRETTOPIC12"
        val incarnations = TopicIncarnations(
            "wow.sales.order.state",
            topicGroup("shop-service", "wow.sales.order.state"),
            InMemoryCheckpointStore(),
        )
        LoggedEvents.of<TopicIncarnations>().use { logged ->
            incarnations.unadoptedAtStart { throw quoting(secret) }.assert().isNull()
            logged.text().assert().contains("cannot be read as the node starts", "cannot read 'amount'")
                .doesNotContain(secret)
        }
    }

    @Test
    fun `a manual job's failed instance, and a store that ends its run, are logged by the reason`(): Unit = runBlocking {
        val secret = "SECRETJOB13"
        val job = ScheduleJob("nightly", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
        val targets = listOf(cart("a") to null, cart("b") to null)
        LoggedEvents.of<ScheduleOps>().use { logged ->
            val runs = runInstances(job, targets, FailureClassification.DEFAULT) { ref, _ ->
                if (ref == cart("a")) throw quoting(secret)
                throw StorageUnavailableException("No answer for $secret.", quoting(secret))
            }
            runs.outcomes.single().reason.assert().contains("cannot read 'amount'").doesNotContain(secret)
            runs.unavailable.assert().doesNotContain(secret)
            logged.text().assert().contains("on ${cart("a")} failed", "ended at ${cart("b")}", "cannot read 'amount'")
                .doesNotContain(secret)
        }
    }

    @Test
    fun `what a node's leases and partitions fail with is logged without what it quotes`(): Unit = runBlocking {
        val secret = "SECRETLEASE14"
        LoggedEvents.of<PartitionOwnership>().use { logged ->
            AcquisitionGate("node-1", "shop-service", 1.seconds, 10.seconds)
                .failed("a heartbeat", StorageUnavailableException("No answer for $secret.", quoting(secret)))
            runPast("node-1", "shop", "stop its timers", "going on") { throw quoting(secret) }
            runPast("node-1", "shop", "save its checkpoints", "going on") {
                throw CancellationException("$secret timed out").also { it.addSuppressed(quoting(secret)) }
            }
            logged.text().assert().contains(
                "holds back its lease acquisitions",
                "StorageUnavailableException: caused by",
                "failed to stop its timers in shop; going on.",
                "failed to save its checkpoints in shop, with a cancellation of its own; going on.",
            ).doesNotContain(secret)
        }
    }

    @Test
    fun `a coroutine failure escaped to NodeFatals is logged without what a described failure quotes`() {
        val secret = "SECRETNC15"
        val fatals = me.ahoo.wow.runtime.health.NodeFatals("node-1")
        LoggedEvents.of<me.ahoo.wow.runtime.health.NodeFatals>().use { logged ->
            fatals.handler.handleException(kotlin.coroutines.EmptyCoroutineContext, quoting(secret))
            logged.text().assert().contains("nothing restarts it", "cannot read 'amount'").doesNotContain(secret)
        }
    }
}
