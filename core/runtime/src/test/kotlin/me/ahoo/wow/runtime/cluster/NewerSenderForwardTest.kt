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

package me.ahoo.wow.runtime.cluster

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CommandBodies
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.CommandGateway
import me.ahoo.wow.runtime.admission.CommandInput
import me.ahoo.wow.runtime.admission.CommandTarget
import me.ahoo.wow.runtime.admission.CommandTransformer
import me.ahoo.wow.runtime.admission.CommittedRequests
import me.ahoo.wow.runtime.admission.Decoded
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.command.CommandIntake
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.timer.ContextTimerFirer
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerOutcomes
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/** Release N+1's deposit: a note release N's [Deposit] does not have, unset unless a sender gives it. */
data class NotedDeposit(val amount: Int = 1, val giftNote: String? = null)

/** Release N+1's deposit with a computed getter release N's [Deposit] does not have. */
data class DoubledDeposit(val amount: Int = 1) {
    val doubled: Int get() = amount * 2
}

/** Release N+1's deposit with a defaulted property release N's [Deposit] does not have. */
data class PrioritisedDeposit(val amount: Int = 1, val priority: Int = 0)

/** A deposit of one release with a write-only property (#7574). */
data class PinnedDeposit(
    val amount: Int = 1,
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String = "none",
)

/** A deposit of one release with a nullable write-only property whose default is not null. */
data class DefaultedPinDeposit(
    val amount: Int = 1,
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String? = "none",
)

/** A means of deposit whose type id its holder declares: a read-only getter of each means. */
@JsonSubTypes(JsonSubTypes.Type(CardMeans::class, name = "card"))
interface DepositMeans

data class CardMeans(val last4: String) : DepositMeans {
    @get:JsonProperty(access = JsonProperty.Access.READ_ONLY)
    val kind: String get() = "card"
}

/** A deposit by a means whose type id it declares an existing property of the means. */
data class MeansDeposit(
    val amount: Int,
    @param:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
    val means: DepositMeans,
)

/** A deposit whose aggregate id is write-only, which Wow's JSON does not write (#7657). */
data class RekeyDeposit(
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val accountId: String,
    val amount: Int = 1,
)

/** An account imported from another system: when it was opened there is write-only. */
data class ImportDeposit(
    val amount: Int,
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val openedAt: Long,
)

/** When an imported account was opened in the other system: a time the node's clock has passed. */
private const val OPENED: Long = 1_764_000_000_000

/** A deposit whose nullable value is kept in no property its body writer writes (#7684): its own field alone. */
class SealedDeposit(val amount: Int = 1, pin: String?) {
    private val secret: String? = pin

    fun secret(): String? = secret
}

/** A deposit whose required value is a constructor parameter no property holds (#7684). */
class CheckedDeposit(val amount: Int = 1, pin: String) {
    init {
        require(pin.isNotEmpty())
    }
}

/** A deposit of one release with a write-only property that has no default (#7574). */
data class RequiredPinDeposit(
    val amount: Int,
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String,
)

/**
 * #7534 in a forward between the nodes of one service during a rollout: node-1 runs release N+1, whose `Deposit` has a
 * property node-2's release N does not have, and node-2 owns the aggregate. The command is built by node-1 as an object
 * (a saga's derived command, a timer's command, a client's body its port or a `Wow-Call` admitted, a record its intake
 * re-routes) and written by the forward. A property nobody gave is not on the wire as a value: an unset nullable one is
 * `null`, which node-2 reads as absent, and a computed getter is not written. A value a sender gave is still refused,
 * never committed without it; a default is a value its class gives, refused as well on every path, which the build
 * reports (`CommandRolloutCompatibilityTest`). Within one release a write-only property reaches the owner (#7574).
 */
class NewerSenderForwardTest : ClusterTestCase() {
    init {
        // These forwards are to reach their owner: one that runs out of time is answered unknown, which they are not
        // about. With the fixture's 1 s, the first forward of a cold JVM on a loaded machine got no reply by its
        // deadline and grace once in twelve runs (the first command node-2 executed, its decide never logged by then).
        cluster = TestCluster(options = fastOptions(forwardTimeout = 10.seconds), leaseClock = FROZEN_LEASES)
    }

    private inline fun <reified C : Any> newer(received: MutableList<Any> = CopyOnWriteArrayList()): AggregateModel<Account> =
        aggregate(CONTEXT, "account") {
            initial { Account() }
            decide<C>(Creation.ALLOWED, name = "$CONTEXT.account.Deposit") { _, body ->
                received += body
                Decision.events(Deposited(1))
            }
            evolve<Deposited> { balance += it.amount }
        }

    /** An account node-2 owns, once both nodes run. */
    private suspend fun ownedByNodeTwo(): Pair<TestNode, TestNode> {
        val (one, two) = cluster.start("node-1", "node-2")
        cluster.awaitStable()
        return one to two
    }

    private fun idOwnedBy(node: String): String = (0 until 64).map { "acc-$it" }.first { ownerOf(it) == node }

    private fun <C : Any> commandOf(id: String, body: C): Command<C> =
        Command("c-$id", "r-$id", TestNode.ref(id), body, wait = WaitPlan.COMMITTED)

    private val clerk = Caller("t", Scope("clerk"), subject = "clerk")

    /** Node-1's gateway: it admits a request with release N+1's [model], executed through node-1's coordinator. */
    private fun TestNode.gatewayOf(model: AggregateModel<Account>): CommandGateway =
        CommandGateway(
            ModelRegistry(listOf(model)),
            mapOf(CONTEXT to coordinator),
            committed = CommittedRequests.NONE,
            policies = WritePolicies.NONE
        )

    /** A client's request for a deposit to the account [id], its body [json] as the client sent it. */
    private fun deposit(id: String, json: String, caller: Caller = clerk, call: CallContext? = null) =
        ServerCommandRequest(
            context = CONTEXT,
            aggregate = "account",
            command = "Deposit",
            body = CommandBody.of(json),
            caller = caller,
            aggregateId = id,
            wait = WaitPlan.COMMITTED,
            call = call,
        )

    /** A service's `Wow-Call` for a clerk's deposit. */
    private val service = Caller(subject = "service:teller", service = true)
    private val call = CallContext(
        commandId = "root-1",
        tenantId = "t",
        scope = Scope("clerk"),
        causation = Causation("root-1", "teller/t/1@1"),
        operator = Operator("clerk", "t"),
    )

    /** An intake of node-1, release N+1's [model], reading the record of [id] with the body [json] (#7534). */
    private suspend fun TestNode.reroute(model: AggregateModel<Account>, id: String, json: String) {
        val topics = InMemoryTopics(1)
        val intake = CommandIntake(
            CONTEXT,
            listOf(model),
            coordinator,
            SourceTopics(topics, "", topics, intake = true),
            admissionOf(),
        )
        val wire = CommandWire(
            type = "$CONTEXT.account.Deposit",
            id = "c-$id",
            requestId = "r-$id",
            ref = TestNode.ref(id),
            body = ClusterCodec.mapper.readTree(json),
        )
        intake.execute(wire, null)
    }

    private fun CommandResult.assertRefused(property: String) {
        status.assert().isEqualTo(CommandResult.Status.REJECTED)
        error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        error!!.violations.assert()
            .containsExactly(Violation.of(property, "unknown-property", "Not a property of its type."))
    }

    @Test
    fun `a saga's command with a property its owner's release lacks, left unset, commits there`(): Unit = runBlocking {
        val (one, two) = ownedByNodeTwo()
        val id = idOwnedBy("node-2")
        val command = commandOf(id, NotedDeposit())

        val settlement = one.coordinator.forward(newer<NotedDeposit>(), command, null)

        settlement.committed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        two.decided.assert().containsExactly(command.id)
    }

    @Test
    fun `the property given a value is refused by the owner, never committed without it`(): Unit = runBlocking {
        val (one, two) = ownedByNodeTwo()
        val id = idOwnedBy("node-2")

        val settlement = one.coordinator.forward(newer<NotedDeposit>(), commandOf(id, NotedDeposit(1, "for you")), null)

        settlement.committed.assertRefused("giftNote")
        two.decided.assert().isEmpty()
    }

    /**
     * #10749: the first attempt committed on a node of release N+1, and its answer was lost. The retry meets an owner
     * of release N, which cannot read the body, so it looks no request id up: its refusal, at ACCEPTED, tells the
     * client nothing of the first attempt. At COMMITTED the client would take a new id, and deposit twice.
     */
    @Test
    fun `a retry its owner cannot read, of a command that committed, ends its wait at once at ACCEPTED`(): Unit =
        runBlocking {
            val (one, two) = ownedByNodeTwo()
            val id = idOwnedBy("node-2")
            val model = newer<PrioritisedDeposit>()
            val command = commandOf(id, PrioritisedDeposit())
            one.coordinator.executeHere(model, command, null).committed.status.assert()
                .isEqualTo(CommandResult.Status.SUCCEEDED)
            val committed = Hop.committed()
            for (plan in listOf(WaitPlan(listOf(committed)), WaitPlan(listOf(committed, Hop.handled(PROJECTOR))))) {
                val retried = one.coordinator.execute(model, command.copyWith(id = "c-2", wait = plan))

                retried.assertRefused("priority")
                retried.hop.assert().isEqualTo(Hop.accepted(CONTEXT))
            }
            two.decided.assert().isEmpty()
        }

    @Test
    fun `a computed getter its owner's release lacks is not written, and the command commits there`(): Unit =
        runBlocking {
            val (one, two) = ownedByNodeTwo()
            val id = idOwnedBy("node-2")
            val command = commandOf(id, DoubledDeposit())

            val settlement = one.coordinator.forward(newer<DoubledDeposit>(), command, null)

            settlement.committed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            two.decided.assert().containsExactly(command.id)
        }

    @Test
    fun `a defaulted property its owner's release lacks is a value its class gives, still refused`(): Unit =
        runBlocking {
            val (one, two) = ownedByNodeTwo()
            val id = idOwnedBy("node-2")

            val settlement = one.coordinator.forward(
                newer<PrioritisedDeposit>(),
                commandOf(id, PrioritisedDeposit()),
                null,
            )

            settlement.committed.assertRefused("priority")
            two.decided.assert().isEmpty()
        }

    @Test
    fun `a client's body through the port, its nullable property left unset, commits on release N`(): Unit =
        runBlocking {
            val (one, two) = ownedByNodeTwo()
            val id = idOwnedBy("node-2")

            val result = one.gatewayOf(newer<NotedDeposit>()).execute(deposit(id, """{"amount":1}"""))

            result.status.assert().describedAs("${result.error}").isEqualTo(CommandResult.Status.SUCCEEDED)
            two.decided.assert().hasSize(1)
        }

    @Test
    fun `a client's body through the port, its defaulted property left unset, is refused by release N`(): Unit =
        runBlocking {
            val (one, two) = ownedByNodeTwo()
            val id = idOwnedBy("node-2")

            val result = one.gatewayOf(newer<PrioritisedDeposit>()).execute(deposit(id, """{"amount":1}"""))

            // The forward writes the object the port read: its default, which no client gave (#7534).
            result.assertRefused("priority")
            two.decided.assert().isEmpty()
        }

    @Test
    fun `a property a client set through the port is refused by its owner of release N`(): Unit = runBlocking {
        val (one, two) = ownedByNodeTwo()
        val id = idOwnedBy("node-2")

        val result = one.gatewayOf(newer<PrioritisedDeposit>()).execute(deposit(id, """{"amount":1,"priority":2}"""))

        result.assertRefused("priority")
        two.decided.assert().isEmpty()
    }

    @Test
    fun `a computed property a client hands back is not written, and commits on its owner of release N`(): Unit =
        runBlocking {
            val (one, two) = ownedByNodeTwo()
            val id = idOwnedBy("node-2")

            val result = one.gatewayOf(newer<DoubledDeposit>()).execute(deposit(id, """{"amount":1,"doubled":2}"""))

            result.status.assert().describedAs("${result.error}").isEqualTo(CommandResult.Status.SUCCEEDED)
            two.decided.assert().hasSize(1)
        }

    @Test
    fun `a Wow-Call relayed to its owner of release N, its nullable property left unset, commits there`(): Unit =
        runBlocking {
            val (one, two) = ownedByNodeTwo()
            val id = idOwnedBy("node-2")

            val result = one.gatewayOf(newer<NotedDeposit>())
                .execute(deposit(id, """{"amount":1}""", caller = service, call = call))

            result.status.assert().describedAs("${result.error}").isEqualTo(CommandResult.Status.SUCCEEDED)
            two.decided.assert().hasSize(1)
        }

    @Test
    fun `a Wow-Call relayed to its owner of release N, its defaulted property left unset, is refused there`(): Unit =
        runBlocking {
            val (one, two) = ownedByNodeTwo()
            val id = idOwnedBy("node-2")

            val result = one.gatewayOf(newer<PrioritisedDeposit>())
                .execute(deposit(id, """{"amount":1}""", caller = service, call = call))

            result.assertRefused("priority")
            two.decided.assert().isEmpty()
        }

    @Test
    fun `a command object a request carries is written from its object, its default refused by release N`(): Unit =
        runBlocking {
            val (one, two) = ownedByNodeTwo()
            val id = idOwnedBy("node-2")
            val request = ServerCommandRequest(
                context = CONTEXT,
                aggregate = "account",
                command = "Deposit",
                body = CommandBody.Value(PrioritisedDeposit()),
                caller = clerk,
                aggregateId = id,
                wait = WaitPlan.COMMITTED,
            )

            val result = one.gatewayOf(newer<PrioritisedDeposit>()).execute(request)

            result.assertRefused("priority")
            two.decided.assert().isEmpty()
        }

    @Test
    fun `a transformer's result is written from its object, its own body too, refused by release N`(): Unit =
        runBlocking {
            val (one, two) = ownedByNodeTwo()
            val id = idOwnedBy("node-2")
            val model = newer<PrioritisedDeposit>()
            // It returns the body it was given.
            val same = object : CommandTransformer {
                override val input = model.commandType(PrioritisedDeposit::class.java)

                override suspend fun transform(input: CommandInput): CommandTarget =
                    CommandTarget(input.type, input.body, input.aggregateId, input.headers)
            }
            val gateway = CommandGateway(
                ModelRegistry(listOf(model)),
                mapOf(CONTEXT to one.coordinator),
                transformers = listOf(same),
                committed = CommittedRequests.NONE,
                policies = WritePolicies.NONE,
            )

            val result = gateway.execute(deposit(id, """{"amount":1}"""))

            result.assertRefused("priority")
            two.decided.assert().isEmpty()
        }

    @Test
    fun `the intake's re-route on a hand-off, its nullable property left unset, commits on release N`(): Unit =
        runBlocking {
            val (one, two) = ownedByNodeTwo()
            val id = idOwnedBy("node-2")

            // Node-1 reads the record of an account node-2 owns now, as an intake does after a hand-off.
            one.reroute(newer<NotedDeposit>(), id, """{"amount":1}""")

            two.decided.assert().containsExactly("c-$id")
        }

    @Test
    fun `the intake's re-route on a hand-off, its defaulted property left unset, is unknown to release N`(): Unit =
        runBlocking {
            val (one, two) = ownedByNodeTwo()
            val id = idOwnedBy("node-2")

            // The owner's unread refusal stays at ACCEPTED, which internal callers treat as unknown (#11185).
            val failure = runCatching { one.reroute(newer<PrioritisedDeposit>(), id, """{"amount":1}""") }
                .exceptionOrNull() as me.ahoo.wow.api.problem.WowProblemException
            failure.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            two.decided.assert().isEmpty()
        }

    @Test
    fun `a timer's own command is written from its object, its default unknown to its owner of release N`(): Unit =
        runBlocking {
            val (one, two) = ownedByNodeTwo()
            val target = TestNode.ref(idOwnedBy("node-2"))
            val firer = ContextTimerFirer(listOf(newer<PrioritisedDeposit>()), one.coordinator, admissionOf())
            // Its stored body holds no default nobody gave; it is read into its class, then written from it.
            val timer = Timer(
                id = "t-priority",
                owner = target,
                key = "deposit",
                version = 1,
                partition = 0,
                rule = ScheduleRule.At(0),
                dueAt = 0,
                target = target,
                commandType = "$CONTEXT.account.Deposit",
                body = """{"amount":1}""",
                sourceRequestId = "req-t-priority",
                sourceAppendId = "append-1",
            )

            val failure = runCatching { firer.fire(timer) }
                .exceptionOrNull() as me.ahoo.wow.api.problem.WowProblemException
            failure.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            two.decided.assert().isEmpty()
        }

    @Test
    fun `an admitted command with the property left unset commits on its owner of release N`(): Unit = runBlocking {
        val (one, two) = ownedByNodeTwo()
        val id = idOwnedBy("node-2")
        val command = commandOf(id, NotedDeposit())

        val result = one.coordinator.execute(newer<NotedDeposit>(), command)

        result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        two.decided.assert().containsExactly(command.id)
    }

    @Test
    fun `a timer's own command scheduled by release N+1 commits on its owner of release N`(): Unit = runBlocking {
        val (one, two) = ownedByNodeTwo()
        val target = TestNode.ref(idOwnedBy("node-2"))
        val firer = ContextTimerFirer(listOf(newer<NotedDeposit>()), one.coordinator, admissionOf())
        // Its body as the schedule stores it: the command object written when it was scheduled.
        val stored = EventCodec().commandBody(target.type, "bank.account.Deposit", NotedDeposit()) { _, _ -> null }
        val body = WowJson.mapper.writeValueAsString(stored)
        val timer = Timer(
            id = "t-noted",
            owner = target,
            key = "deposit",
            version = 1,
            partition = 0,
            rule = ScheduleRule.At(0),
            dueAt = 0,
            target = target,
            commandType = "$CONTEXT.account.Deposit",
            body = body,
            sourceRequestId = "req-t-noted",
            sourceAppendId = "append-1",
        )

        firer.fire(timer).assert().isEqualTo(TimerOutcomes.COMMITTED)
        two.decided.assert().containsExactly(timer.requestId)
    }

    @Test
    fun `a timer's write-only value that held null fires as null, not as its default`() {
        val type = "$CONTEXT.account.Deposit"
        val target = TestNode.ref("acc-1")
        // Its body as the schedule stores it, read back as the timer reads its own context's stored command.
        val stored = EventCodec().commandBody(target.type, type, DefaultedPinDeposit(1, null)) { _, _ -> null }
        val wire = CommandWire(type, "t-pin#1", "t-pin#1", target, stored)

        stored.toString().assert().isEqualTo("""{"amount":1,"pin":null}""")
        ClusterCodec.storedCommand(newer<DefaultedPinDeposit>(), wire)!!.body.assert()
            .isEqualTo(DefaultedPinDeposit(1, null))
    }

    /**
     * Routes a command of the [body] given an account's id from node-1 to node-2, which owns the account and decides
     * it with [model].
     */
    private suspend fun forwardToTwo(model: AggregateModel<Account>, body: (String) -> Any): CommandResult {
        val (one, two) = ownedByNodeTwo()
        val command = commandOf(idOwnedBy("node-2"), body(idOwnedBy("node-2")))
        val owner = ForwardEndpoint(two.coordinator, listOf(model), listOf(two.ownership))
        val router = PartitionedRouter(listOf(one.ownership), { _, request -> owner.forward(request) }, cluster.options)
        return router.route(model, command, null) { error("${command.id} runs on its owner") }.committed
    }

    @Test
    fun `a write-only aggregate id reaches its owner, which reads it from the command`(): Unit = runBlocking {
        val received = CopyOnWriteArrayList<Any>()
        val model = aggregate<Account>(CONTEXT, "account") {
            initial { Account() }
            decide<RekeyDeposit>(Creation.ALLOWED, name = "$CONTEXT.account.Deposit") { _, body ->
                received += body
                Decision.events(Deposited(1))
            }
            aggregateId<RekeyDeposit> { it.accountId }
            evolve<Deposited> { balance += it.amount }
        }

        val committed = forwardToTwo(model) { id -> RekeyDeposit(id) }

        committed.status.assert().describedAs("${committed.error}").isEqualTo(CommandResult.Status.SUCCEEDED)
        received.assert().containsExactly(RekeyDeposit(committed.ref.id))
        model.aggregateIdOf(received.single()).assert().isEqualTo(committed.ref.id)
    }

    @Test
    fun `a creation whose write-only occurred-at is forwarded commits at the time it declares`(): Unit = runBlocking {
        val decidedAt = CopyOnWriteArrayList<Long>()
        val model = aggregate<Account>(CONTEXT, "account") {
            initial { Account() }
            decide<ImportDeposit>(Creation.REQUIRED, name = "$CONTEXT.account.Deposit") { _, _ ->
                decidedAt += now
                Decision.events(Deposited(1))
            }
            occurredAt<ImportDeposit> { it.openedAt }
            evolve<Deposited> { balance += it.amount }
        }

        val committed = forwardToTwo(model) { ImportDeposit(1, OPENED) }

        committed.status.assert().describedAs("${committed.error}").isEqualTo(CommandResult.Status.SUCCEEDED)
        decidedAt.assert().containsExactly(OPENED)
    }

    @Test
    fun `a value whose type id its holder declares, a read-only getter, reaches the owner of the same release`(): Unit =
        runBlocking {
            val (one, two) = ownedByNodeTwo()
            val id = idOwnedBy("node-2")
            val received = CopyOnWriteArrayList<Any>()
            val model = newer<MeansDeposit>(received)
            val owner = ForwardEndpoint(two.coordinator, listOf(model), listOf(two.ownership))
            val router =
                PartitionedRouter(listOf(one.ownership), { _, request -> owner.forward(request) }, cluster.options)
            val command = commandOf(id, MeansDeposit(1, CardMeans("4242")))

            val settlement = router.route(model, command, null) { error("${command.id} runs on its owner") }

            settlement.committed.status.assert().describedAs("${settlement.committed.error}")
                .isEqualTo(CommandResult.Status.SUCCEEDED)
            received.assert().containsExactly(MeansDeposit(1, CardMeans("4242")))
        }

    @Test
    fun `a write-only property reaches the owner of the same release with the value its sender gave`(): Unit =
        runBlocking {
            val (one, two) = ownedByNodeTwo()
            val id = idOwnedBy("node-2")
            val received = CopyOnWriteArrayList<Any>()
            val model = newer<PinnedDeposit>(received)
            val owner = ForwardEndpoint(two.coordinator, listOf(model), listOf(two.ownership))
            val router =
                PartitionedRouter(listOf(one.ownership), { _, request -> owner.forward(request) }, cluster.options)
            val command = commandOf(id, PinnedDeposit(1, "1234"))

            val settlement = router.route(model, command, null) { error("${command.id} runs on its owner") }

            settlement.committed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            received.assert().containsExactly(PinnedDeposit(1, "1234"))
        }

    @Test
    fun `a write-only property a client gave, with no default, reaches the owner of the same release`(): Unit =
        runBlocking {
            val (one, two) = ownedByNodeTwo()
            val id = idOwnedBy("node-2")
            val received = CopyOnWriteArrayList<Any>()
            val model = newer<RequiredPinDeposit>(received)
            val owner = ForwardEndpoint(two.coordinator, listOf(model), listOf(two.ownership))
            val router =
                PartitionedRouter(listOf(one.ownership), { _, request -> owner.forward(request) }, cluster.options)
            // The body as the admitting node's port read it from the client's request.
            val read = CommandBodies(ClusterCodec.mapper)
                .decode(
                    CommandBody.Bytes("""{"amount":1,"pin":"1234"}""".toByteArray()),
                    RequiredPinDeposit::class.java,
                )
            val command = commandOf(id, (read as Decoded).value)

            val settlement = router.route(model, command, null) { error("${command.id} runs on its owner") }

            settlement.committed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            received.assert().containsExactly(RequiredPinDeposit(1, "1234"))
        }

    /** A client's [json] for [type], [model]'s, read as the admitting node's port reads it, forwarded to its owner. */
    private suspend fun forwarded(model: AggregateModel<Account>, type: Class<*>, json: String): CommandResult {
        val (one, two) = ownedByNodeTwo()
        val id = idOwnedBy("node-2")
        val owner = ForwardEndpoint(two.coordinator, listOf(model), listOf(two.ownership))
        val router = PartitionedRouter(listOf(one.ownership), { _, request -> owner.forward(request) }, cluster.options)
        val read = CommandBodies(ClusterCodec.mapper).decode(CommandBody.Bytes(json.toByteArray()), type)
        val command = commandOf(id, (read as Decoded).value)
        return router.route(model, command, null) { error("${command.id} runs on its owner") }.committed
    }

    @Test
    fun `a nullable value its class keeps in no property it writes reaches the owner as null through a forward`():
        Unit = runBlocking {
        // What the Manifest's generation refuses a command class for (#7684): the forward writes what the class reads,
        // and it reads this value into no property it writes, so the owner reads the body without it.
        val received = CopyOnWriteArrayList<Any>()

        val result = forwarded(
            newer<SealedDeposit>(received),
            SealedDeposit::class.java,
            """{"amount":1,"pin":"1234"}"""
        )

        result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        (received.single() as SealedDeposit).secret().assert().isNull()
    }

    @Test
    fun `a required value its class keeps in no property it writes fails to read on the owner through a forward`():
        Unit = runBlocking {
        val received = CopyOnWriteArrayList<Any>()

        val result = forwarded(
            newer<CheckedDeposit>(received),
            CheckedDeposit::class.java,
            """{"amount":1,"pin":"1234"}"""
        )

        result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        result.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        received.assert().isEmpty()
    }
}
