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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.ledger.RetryParked
import me.ahoo.wow.api.lifecycle.DeleteAggregate
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.CommandBusyException
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.InFlightLimit
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.admission.AuthorizerFailedException
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.CommandValidator
import me.ahoo.wow.runtime.admission.CommittedRequests
import me.ahoo.wow.runtime.admission.CreationIds
import me.ahoo.wow.runtime.admission.UnprovenRefusalException
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.cancelledByFatal
import me.ahoo.wow.runtime.carrying
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.overflown
import me.ahoo.wow.runtime.subscription.HandledEntry
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.tenant.TenantPolicy
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TopicProducer
import me.ahoo.wow.spi.transport.TransportUnavailableException
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * #10327: a command its serving service refuses at the topic intake is observed as refused, as one refused at any other
 * entrance is: once a record, with its aggregate type and the refusal's code, whether or not anybody waits for it. A
 * command that is retried or parked is not refused.
 */
class IntakeRefusalsObservedTest : CommandIntakeFixtures() {
    private val refused = CopyOnWriteArrayList<ObservedEvent.Refused>()
    private val signalled = CopyOnWriteArrayList<WaitSignal>()
    private val observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            if (event is ObservedEvent.Refused) refused += event
        }
    }

    /** Denies whoever it is asked about, and gives no answer about [UNANSWERED]. */
    private val authorizer = CommandAuthorizer { caller, _ ->
        check(caller.subject != UNANSWERED) { "The policy store is down." }
        Authorization.Denied.of("Only a clerk may do this.", DENIED)
    }

    private val log = InMemoryEventLog()

    /** The intake of the stock context, whose items are all of [TENANT]. Its coordinator observes nothing. */
    private fun intake(
        producer: TopicProducer = topics,
        limit: InFlightLimit = InFlightLimit(),
        ledgerOnly: Boolean = false,
        authorizer: CommandAuthorizer = this.authorizer,
    ) = CommandIntake(
        STOCK,
        listOf(stock.model),
        WaitCoordinator(
            Executor(Kernel(log), limit = limit),
            WaitRegistry(),
            SubscriptionDirectory.NONE,
            SignalSender { _, signal, _ -> signalled += signal },
            Origin(STOCK_SERVICE, "stock-1"),
            WaitOptions(),
        ),
        SourceTopics(topics, PREFIX, producer, intake = true),
        admissionOf(
            creations = CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(log)),
            validators = listOf(
                CommandValidator {
                    if (it.body == Reserve(0)) listOf(Violation.of("quantity", "min", "At least 1.")) else emptyList()
                },
            ),
            tenants = TenantPolicy.fixed(mapOf(ITEM to TENANT)),
            authorizer = authorizer,
        ),
        ledgerOnly = ledgerOnly,
        observer = observer,
    )

    private fun wire(
        type: String = "stock.item.Reserve",
        ref: AggregateRef = ITEM.ref(TENANT, "i-1"),
        body: Any = Reserve(1),
        requestId: String = "r-1",
    ): CommandWire = ClusterCodec.wire(type, Command("c-1", requestId, ref, body), actingTenant = TENANT)

    /** A reservation of the caller [subject], as a relaying node writes it: the authorizer is asked about no other. */
    private fun relayed(subject: String): CommandWire {
        val caller = Caller.of(TENANT, Scope.NONE, subject)
        val command =
            Command("c-1", "r-1", ITEM.ref(TENANT, "i-1"), Reserve(1), operator = caller.toOperator(), caller = caller)
        return ClusterCodec.wire("stock.item.Reserve", command, actingTenant = TENANT, relayed = true)
    }

    /** An operator's retry of an item the node has not parked, sent by the saga of [source]. */
    private fun ledger(source: String): CommandWire {
        val parked = ITEM.ref(TENANT, "i-parked")
        val target = Ledger.targetOf(STOCK, Ledger.parkedId(STOCK_SERVICE, STOCK, CommandIntake.NAME, parked))
        return wire(Ledger.RETRY_PARKED, target, RetryParked.of(CommandIntake.NAME, parked)).copyWith(
            causation = Causation("root", "root"),
            replyTo = ReplyTo(source, "OpsSaga.onParked", ORDER.ref(TENANT, "entry-1"), 1),
        )
    }

    /** What the intake refuses, with the aggregate type and the code each is observed with. */
    private val refusals: Map<String, Pair<CommandWire, ObservedEvent.Refused>> = mapOf(
        "denied" to (relayed("alice") to ObservedEvent.Refused(ITEM, DENIED)),
        "unknown aggregate type" to
            (wire(ref = SHELF.ref(TENANT, "s-1")) to ObservedEvent.Refused(SHELF, FrameworkCodes.COMMAND_UNHANDLED)),
        "unknown command type" to (wire("stock.item.Unknown") to item(FrameworkCodes.COMMAND_UNHANDLED)),
        "malformed body" to (
            wire().copyWith(body = ClusterCodec.mapper.readTree("""{"quantity":1,"giftNote":"for you"}""")) to
                item(FrameworkCodes.COMMAND_MALFORMED)
            ),
        "wrong tenant" to (wire(ref = ITEM.ref("acme", "i-1")) to item(FrameworkCodes.COMMAND_MALFORMED)),
        "no aggregate named" to (
            wire(Lifecycle.DELETE_AGGREGATE, ITEM.unassigned(TENANT), DeleteAggregate()) to
                item(FrameworkCodes.COMMAND_MALFORMED)
            ),
        "invalid" to (wire(body = Reserve(0)) to item(FrameworkCodes.COMMAND_INVALID)),
        "voided creation" to (
            wire(ref = ITEM.unassigned(TENANT), requestId = VOIDED) to item(FrameworkCodes.COMMAND_REQUEST_VOIDED)
            ),
        "blank id" to (wire().copyWith(id = " ") to item(FrameworkCodes.COMMAND_MALFORMED)),
        "blank id, unknown command type" to
            (wire("stock.item.Unknown").copyWith(id = "") to item(FrameworkCodes.COMMAND_UNHANDLED)),
        "blank id, no answer of the authorizer" to
            (relayed(UNANSWERED).copyWith(id = "") to item(FrameworkCodes.COMMAND_MALFORMED)),
        "ledger action of another saga than the ops context's" to
            (ledger(SALES) to ObservedEvent.Refused(LEDGER, FrameworkCodes.AUTH_FORBIDDEN)),
        "ledger action of another saga, blank id" to
            (ledger(SALES).copyWith(id = "") to ObservedEvent.Refused(LEDGER, FrameworkCodes.AUTH_FORBIDDEN)),
        "unknown ledger action" to (
            ledger(Ledger.OPS_CONTEXT).copyWith(type = "wow.ledger.Unknown") to
                ObservedEvent.Refused(LEDGER, FrameworkCodes.COMMAND_MALFORMED)
            ),
    )

    private fun item(code: String) = ObservedEvent.Refused(ITEM, code)

    @Test
    fun `each refused record is observed once with its type and code, whether or not anybody waits for it`(): Unit =
        runBlocking {
            log.voidRequest(ITEM.ref(TENANT, "i-voided"), VOIDED)
            val intake = intake()
            val wait = WaitContext(
                "w-1",
                Origin(SALES_SERVICE, "sales-1"),
                listOf(Hop.committed(STOCK)),
                System.currentTimeMillis() + 60_000,
            )
            val reply = ReplyTo(SALES, "OrderSaga.onOrderPlaced", ORDER.ref(TENANT, "o-1"), 1)
            val expected = refusals.mapValues { (_, refusal) -> listOf(refusal.second) }

            // Nobody waits and no receipt is asked for: every refusal settles and is observed once.
            observedOf { intake.execute(it.copyWith(replyTo = null), null) }.assert().isEqualTo(expected)
            // With a live wait and no receipt: still observed once.
            observedOf { intake.execute(it.copyWith(replyTo = null), wait) }.assert().isEqualTo(expected)
            // With replyTo set, server-owned refusals proven in the lane (or voided / blank-id / ledger) and
            // caller/relayed refusals (which stay at ACCEPTED by design) settle and are observed; unproven
            // server-owned ACCEPTED refusals throw UnprovenRefusalException and are not observed.
            val unproven = setOf("unknown aggregate type", "no aggregate named")
            refusals.forEach { (name, refusal) ->
                refused.clear()
                val withReply = refusal.first.copyWith(replyTo = refusal.first.replyTo ?: reply)
                if (name in unproven) {
                    runCatching { intake.execute(withReply, wait) }.exceptionOrNull()
                        .assert().describedAs(name).isInstanceOf(UnprovenRefusalException::class.java)
                    refused.assert().describedAs(name).isEmpty()
                } else {
                    intake.execute(withReply, wait)
                    refused.toList().assert().describedAs(name).isEqualTo(listOf(refusal.second))
                }
            }
        }

    /** What is observed as refused while [handling] runs on each of [refusals], none of which fails. */
    private suspend fun observedOf(handling: suspend (CommandWire) -> Unit): Map<String, List<ObservedEvent.Refused>> =
        refusals.mapValues { (_, refusal) ->
            refused.clear()
            handling(refusal.first)
            refused.toList()
        }

    /**
     * Whatever is executed, rejected by its aggregate, or fails to be retried and then parked. A busy node's executor
     * observes its own refusal of each attempt, as for a command of any entrance: the intake adds none.
     */
    @Test
    fun `a command that is executed, or fails to be retried, is never observed as refused by the intake`(): Unit =
        runBlocking {
            val busy = InFlightLimit(1).also { it.tryAcquire() }
            val cases: Map<String, Pair<suspend () -> Unit, Class<out Exception>?>> = mapOf(
                "no answer of the authorizer" to
                    (suspend { execute(relayed(UNANSWERED)) } to AuthorizerFailedException::class.java),
                "a busy node" to
                    (suspend { execute(wire(), intake(limit = busy)) } to CommandBusyException::class.java),
                "a failed decision" to
                    (suspend { execute(wire(body = Reserve(BREAKING))) } to WowProblemException::class.java),
                "rejected by its aggregate" to (suspend { execute(wire(body = Reserve(AVAILABLE + 1))) } to null),
                "committed" to (suspend { execute(wire()) } to null),
                "sent again" to (suspend { execute(wire()) } to null),
                "an operator's action" to (suspend { execute(ledger(Ledger.OPS_CONTEXT)) } to null),
            )
            cases.mapValues { (_, case) -> runCatching { case.first() }.exceptionOrNull()?.javaClass }
                .assert().isEqualTo(cases.mapValues { (_, case) -> case.second })
            refused.assert().isEmpty()
        }

    @Test
    fun `a fatal error below what the authorizer failed with is thrown, any other failure no answer`(): Unit =
        runBlocking {
            suspend fun failing(failure: Throwable): Throwable? = runCatching {
                execute(relayed("alice"), intake(authorizer = CommandAuthorizer { _, _ -> throw failure }))
            }.exceptionOrNull()
            carrying(OutOfMemoryError("heap")).forEach { failure ->
                failing(failure).assert().describedAs(failure.toString())
                    .isInstanceOf(OutOfMemoryError::class.java).hasMessage("heap")
            }
            listOf(overflown(), cancelledByFatal()).forEach { failure ->
                failing(failure).assert().describedAs(failure.toString())
                    .isInstanceOf(AuthorizerFailedException::class.java)
            }
            refused.assert().isEmpty()
        }

    @Test
    fun `a command for the context at a ledger-only intake is observed once as refused, with no receipt and no signal`():
        Unit = runBlocking {
        val ledgerOnly = intake(ledgerOnly = true)
        val wait = WaitContext(
            "w-ledger-only",
            Origin(SALES_SERVICE, "sales-1"),
            listOf(Hop.committed(STOCK)),
            System.currentTimeMillis() + 60_000,
        )
        val reply = ReplyTo(SALES, "OrderSaga.onOrderPlaced", ORDER.ref(TENANT, "o-1"), 1)
        val first = wire().copyWith(replyTo = reply)
        val sameType = wire(requestId = "r-2").copyWith(id = "c-2", replyTo = reply)
        val blankId = wire("stock.item.Unknown").copyWith(id = " ", replyTo = null)

        LoggedEvents.of<CommandIntake>().use { logged ->
            ledgerOnly.execute(first, wait).assert().isEqualTo(HandledEntry.NOTHING)
            ledgerOnly.execute(sameType, wait).assert().isEqualTo(HandledEntry.NOTHING)
            ledgerOnly.execute(blankId, wait).assert().isEqualTo(HandledEntry.NOTHING)
            ledgerOnly.execute(ledger(Ledger.OPS_CONTEXT), wait).assert().isEqualTo(HandledEntry.NOTHING)

            logged.messages.size.assert().isEqualTo(2)
            logged.messages[0].assert()
                .contains("stock.item.Reserve")
                .contains("from $SALES")
                .contains("wow.kafka.command-intake.enabled")
            logged.messages[1].assert()
                .contains("stock.item.Unknown")
                .contains("wow.kafka.command-intake.enabled")
                .doesNotContain("from $SALES")
        }

        refused.assert().containsExactly(
            item(FrameworkCodes.COMMAND_UNHANDLED),
            item(FrameworkCodes.COMMAND_UNHANDLED),
            item(FrameworkCodes.COMMAND_UNHANDLED),
        )
        signalled.assert().isEmpty()
        topics.messages(PREFIX + "wow.$SALES.receipts").assert().isEmpty()
    }

    private suspend fun execute(wire: CommandWire, intake: CommandIntake = intake()) {
        intake.execute(wire, null)
    }

    /** Fails the first [failures] sends as a broker that does not answer does. */
    private inner class FlakyProducer(private var failures: Int) : TopicProducer {
        override suspend fun send(topic: String, messages: List<TopicMessage>) {
            if (failures-- > 0) throw TransportUnavailableException("The broker does not answer.")
            topics.send(topic, messages)
        }
    }

    @Test
    fun `a refusal whose receipt cannot be sent yet is observed only once it is settled`(): Unit = runBlocking {
        val intake = intake(FlakyProducer(failures = 2))
        val unknown = wire("stock.item.Unknown")
            .copyWith(replyTo = ReplyTo(SALES, "OrderSaga.onOrderPlaced", ORDER.ref(TENANT, "o-1"), 1))
        repeat(2) {
            runCatching { intake.execute(unknown, null) }.exceptionOrNull().assert()
                .isInstanceOf(TransportUnavailableException::class.java)
            refused.assert().isEmpty()
        }
        intake.execute(unknown, null)
        refused.assert().containsExactly(item(FrameworkCodes.COMMAND_UNHANDLED))
    }

    @Test
    fun `a node's observer is told of the record its intake refuses, and of none it parks`(): Unit = runBlocking {
        val node = stockNode(observer = observer).also { it.start() }
        val broken = reserve("c-broken", BREAKING, item = "i-broken")
        eventually { stockBackends.backends(STOCK).ledger.parked(INTAKE, broken.ref) != null }
        val unknown = wire("stock.item.Unknown")
        topics.send(COMMANDS, CommandMessages.command(unknown, Partitioner.partitionOf(unknown.ref, PARTITIONS)))
        val later = reserve("c-later", 1, item = "i-1")
        eventually { later.id in stock.decided }
        eventually { checkpoint(node, unknown.ref) >= 2L }
        refused.assert().containsExactly(item(FrameworkCodes.COMMAND_UNHANDLED))
    }

    private companion object {
        const val DENIED = "stock.clerks-only"
        const val UNANSWERED = "unanswered"
        const val VOIDED = "r-voided"
        val SHELF = AggregateType(STOCK, "shelf")
        val LEDGER = AggregateType(STOCK, Ledger.NAMESPACE)
    }
}
