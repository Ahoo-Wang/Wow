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
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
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

/** A deposit of one release with a write-only property that has no default (#7574). */
data class RequiredPinDeposit(
    val amount: Int,
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String,
)

/**
 * #7534 in a forward between the nodes of one service during a rollout: node-1 runs release N+1, whose `Deposit` has a
 * property node-2's release N does not have, and node-2 owns the aggregate. The command is built by node-1 as an object
 * (a saga's derived command, a timer's command, an admitted command once read) and written by the forward. A property
 * nobody gave is not on the wire as a value: an unset nullable one is `null`, which node-2 reads as absent, and a
 * computed getter is not written. A value a sender gave is still refused, never committed without it; a default is a
 * value its class gives, refused as well. Within one release a write-only property reaches the owner (#7574).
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

    /** Node-1's gateway: it admits a request with release N+1's [model] and executes it through node-1's coordinator. */
    private fun TestNode.gatewayOf(model: AggregateModel<Account>): CommandGateway =
        CommandGateway(ModelRegistry(listOf(model)), mapOf(CONTEXT to coordinator), committed = CommittedRequests.NONE)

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
    fun `a client's body through the port, its defaulted property left unset, commits on its owner of release N`(): Unit =
        runBlocking {
            val (one, two) = ownedByNodeTwo()
            val id = idOwnedBy("node-2")

            val result = one.gatewayOf(newer<PrioritisedDeposit>()).execute(deposit(id, """{"amount":1}"""))

            result.status.assert().describedAs("${result.error}").isEqualTo(CommandResult.Status.SUCCEEDED)
            two.decided.assert().hasSize(1)
        }

    @Test
    fun `a property a client set through the port is still refused by its owner of release N`(): Unit = runBlocking {
        val (one, two) = ownedByNodeTwo()
        val id = idOwnedBy("node-2")

        val result = one.gatewayOf(newer<PrioritisedDeposit>()).execute(deposit(id, """{"amount":1,"priority":2}"""))

        result.assertRefused("priority")
        two.decided.assert().isEmpty()
    }

    @Test
    fun `a computed property a client hands back is carried as it sent it, and refused by release N`(): Unit =
        runBlocking {
            val (one, two) = ownedByNodeTwo()
            val id = idOwnedBy("node-2")

            val result = one.gatewayOf(newer<DoubledDeposit>()).execute(deposit(id, """{"amount":1,"doubled":2}"""))

            result.assertRefused("doubled")
            two.decided.assert().isEmpty()
        }

    @Test
    fun `a Wow-Call relayed to its owner of release N carries the body its caller sent`(): Unit = runBlocking {
        val (one, two) = ownedByNodeTwo()
        val id = idOwnedBy("node-2")
        val service = Caller(subject = "service:teller", service = true)
        val call = CallContext(
            commandId = "root-1",
            tenantId = "t",
            scope = Scope("clerk"),
            causation = Causation("root-1", "teller/t/1@1"),
            operator = Operator("clerk", "t"),
        )

        val result = one.gatewayOf(newer<PrioritisedDeposit>())
            .execute(deposit(id, """{"amount":1}""", caller = service, call = call))

        result.status.assert().describedAs("${result.error}").isEqualTo(CommandResult.Status.SUCCEEDED)
        two.decided.assert().hasSize(1)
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
            // It returns the body it was given: a transformer is the one place meant to change a command.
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
            )

            val result = gateway.execute(deposit(id, """{"amount":1}"""))

            result.assertRefused("priority")
            two.decided.assert().isEmpty()
        }

    @Test
    fun `the intake's re-route on a hand-off carries the topic's body as it was, and commits on release N`(): Unit =
        runBlocking {
            val (one, two) = ownedByNodeTwo()
            val id = idOwnedBy("node-2")
            val topics = InMemoryTopics(1)
            // Node-1 reads the record of an account node-2 owns now, as an intake does after a hand-off.
            val intake = CommandIntake(
                CONTEXT,
                listOf(newer<PrioritisedDeposit>()),
                one.coordinator,
                SourceTopics(topics, "", topics, intake = true),
                admissionOf(),
            )
            val wire = CommandWire(
                type = "$CONTEXT.account.Deposit",
                id = "c-$id",
                requestId = "r-$id",
                ref = TestNode.ref(id),
                body = ClusterCodec.mapper.readTree("""{"amount":1}"""),
            )

            intake.execute(wire, null)

            two.decided.assert().containsExactly("c-$id")
        }

    @Test
    fun `a timer's own command is written from its object, its default refused by its owner of release N`(): Unit =
        runBlocking {
            val (one, two) = ownedByNodeTwo()
            val target = TestNode.ref(idOwnedBy("node-2"))
            val firer = ContextTimerFirer(listOf(newer<PrioritisedDeposit>()), one.coordinator, admissionOf())
            // Its stored body, as the schedule stored it, holds no default nobody gave; it is read into its class.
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
            )

            firer.fire(timer).assert().isEqualTo(TimerOutcomes.REJECTED)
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
}
