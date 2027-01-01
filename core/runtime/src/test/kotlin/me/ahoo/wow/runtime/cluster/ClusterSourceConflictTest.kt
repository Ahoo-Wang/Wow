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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.ScheduleContext
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.RefusedCommand
import me.ahoo.wow.kernel.SourceCommitConflictException
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.runtime.admission.AdmittedCommand
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.subscription.RetryPolicy
import me.ahoo.wow.runtime.subscription.RuntimeFailures
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.timer.ContextTimerFirer
import me.ahoo.wow.runtime.timer.TimerLoop
import me.ahoo.wow.runtime.timer.TimerOptions
import me.ahoo.wow.runtime.timer.TimerRunner
import me.ahoo.wow.runtime.wait.Settlement
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.timer.TimerStatus
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode
import tools.jackson.databind.exc.MismatchedInputException
import tools.jackson.databind.node.ObjectNode
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A command's source commit between the nodes of a service: it reaches the owner that compares it, and the owner's
 * conflict comes back as the same failure, neither an unknown outcome, which is retried, nor a refusal, after which the
 * sender would run the command itself. Only a record as a timer writes it keeps the source its sender wrote.
 */
class ClusterSourceConflictTest : ClusterTestCase() {
    init {
        cluster = TestCluster(options = fastOptions(forwardTimeout = 10.seconds), leaseClock = FROZEN_LEASES)
    }

    private fun idsOwnedBy(node: String): List<String> = (0 until 64).map { "acc-$it" }.filter { ownerOf(it) == node }

    private fun timer(account: String) = Timer(
        id = "t-$account",
        owner = TestNode.ref("owner"),
        key = "deposit-$account",
        version = 1,
        partition = 0,
        rule = ScheduleRule.At(0),
        dueAt = 0,
        target = TestNode.ref(account),
        commandType = "$CONTEXT.account.Deposit",
        body = """{"amount":1}""",
        sourceRequestId = "req-$account",
        sourceAppendId = SENT,
    )

    @Test
    fun `a target another node owns conflicts there, and the sender parks at once, running nothing itself`(): Unit =
        runBlocking {
            val (one, two) = cluster.start("node-1", "node-2")
            cluster.awaitStable()
            val (heldId, unnamedId, freeId) = idsOwnedBy("node-2")
            val (held, unnamed, free) = listOf(heldId, unnamedId, freeId).map(::timer)
            cluster.log.voidRequest(held.target, held.requestId, STORED)
            cluster.log.voidRequest(unnamed.target, unnamed.requestId, null)
            val store = InMemoryTimerStore()
            val ledger = InMemoryFailureLedger()
            listOf(held, unnamed, free).forEach { store.put(it).assert().isTrue() }
            val loop = TimerLoop(
                TimerOptions(
                    pollInterval = 5.milliseconds,
                    retry = RetryPolicy(maxAttempts = 10, initialBackoff = 1.milliseconds, maxBackoff = 5.milliseconds),
                ),
            )
            val runner = TimerRunner(
                CONTEXT,
                store,
                ledger,
                ContextTimerFirer(listOf(one.model), one.coordinator, admissionOf()),
                loop,
                RuntimeFailures.DEFAULT,
            )
            suspend fun status(timer: Timer): Timer = store.find(timer.owner, timer.key)!!
            try {
                runner.startPartition(0)
                eventually { listOf(held, unnamed).all { status(it).status == TimerStatus.PARKED } }
                eventually { status(free).status == TimerStatus.FIRED }
            } finally {
                runner.stop()
                loop.close()
            }

            listOf(held, unnamed).forEach { status(it).attempts.assert().describedAs(it.key).isEqualTo(1) }
            status(free).outcome.assert().isEqualTo(TimerOutcomes.COMMITTED)
            val parkedBy = SubscriptionId(CONTEXT, TimerOptions.PARKED_SUBSCRIPTION)
            ledger.parked(parkedBy, held.target)!!.reason.assert().contains("'$SENT'", "'$STORED'")
            ledger.parked(parkedBy, unnamed.target)!!.reason.assert()
                .contains("'$SENT'", "with no source commit id stored")
            // Forwarded once each, decided by the owner alone, and by nobody where it conflicts.
            cluster.forwards.map { it.command.requestId }.assert()
                .containsExactlyInAnyOrder(held.requestId, unnamed.requestId, free.requestId)
            cluster.forwards.map { it.command.sourceAppendId }.assert().containsOnly(SENT)
            one.decided.assert().isEmpty()
            two.decided.assert().containsExactly(free.requestId)
            cluster.log.read(free.target).toList().single().sourceAppendId.assert().isEqualTo(SENT)
            listOf(held, unnamed).forEach { cluster.log.read(it.target).toList().assert().isEmpty() }
        }

    @Test
    fun `a forward's conflict is thrown to its sender as its own kernel throws it`(): Unit = runBlocking {
        val (one, _) = cluster.start("node-1", "node-2")
        cluster.awaitStable()
        val target = TestNode.ref(idsOwnedBy("node-2").first())
        cluster.log.voidRequest(target, REQUEST, STORED)
        val command = Command(
            REQUEST,
            REQUEST,
            target,
            Deposit(),
            headers = SCHEDULE.headers(),
            sourceAppendId = SENT,
        )

        val conflict = assertThrows<SourceCommitConflictException> { one.coordinator.forward(one.model, command, null) }

        conflict.run { listOf(ref, requestId, sent, stored) }.assert().isEqualTo(listOf(target, REQUEST, SENT, STORED))
    }

    /** Nothing but a timer's command is compared, on the node that owns its target as on the one that sent it. */
    @Test
    fun `a forward no timer sent stores none of the source it names, and its repeat from another is answered`(): Unit =
        runBlocking {
            val (one, two) = cluster.start("node-1", "node-2")
            cluster.awaitStable()
            val target = TestNode.ref(idsOwnedBy("node-2").first())
            val ordinary = Command("c-1", "r-1", target, Deposit(), sourceAppendId = SENT)

            val first = one.coordinator.forward(one.model, ordinary, null)
            val again = one.coordinator.forward(one.model, ordinary.copyWith(sourceAppendId = STORED), null)

            listOf(first, again).map { it.committed.duplicate }.assert().containsExactly(false, true)
            two.decided.assert().containsExactly("c-1")
            cluster.log.read(target).toList().single().sourceAppendId.assert().isNull()
        }

    /**
     * A timer's record the intake of one node cannot read, its target another node's: that one proves the refusal, and
     * compares the source it was sent from, so the refusal is forwarded with what tells it from an ordinary command's.
     */
    @Test
    fun `the refusal of an unread timer's command keeps its source and its schedule to its target's owner`(): Unit =
        runBlocking {
            val (one, _) = cluster.start("node-1", "node-2")
            cluster.awaitStable()
            val (heldId, freeId) = idsOwnedBy("node-2")
            suspend fun refuse(account: String): Settlement {
                val unread = wire(SENT).copyWith(
                    id = "wow:$account",
                    requestId = "wow:$account",
                    ref = TestNode.ref(account),
                    body = ClusterCodec.mapper.readTree("""{"since":"2.0"}"""),
                    causation = Causation("root", "sales.order/t/o-1@1"),
                )
                val malformed = ClusterCodec.command(one.model, unread) as WireCommand.Malformed
                val type = one.model.commandType(Deposit::class.java)
                val proven = admissionOf().proveUnread(one.model, type, unread, malformed.error) as AdmittedCommand.Run
                return one.coordinator.forward(one.model, proven.command, null)
            }
            cluster.log.voidRequest(TestNode.ref(heldId), "wow:$heldId", STORED)

            assertThrows<SourceCommitConflictException> { refuse(heldId) }.stored.assert().isEqualTo(STORED)
            refuse(freeId).rejection!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)

            cluster.forwards.assert().hasSize(2)
            cluster.forwards.map { it.command }.forEach {
                it.type.assert().isEqualTo(RefusedCommand.WIRE_TYPE)
                it.admittedSource().assert().isEqualTo(SENT)
                ScheduleContext.of(it.headers).assert().isEqualTo(SCHEDULE)
            }
        }

    @Test
    fun `a reply's conflict is written as an object, an unnamed source left out, and read back`() {
        mapOf(
            SourceConflict(STORED) to """{"storedSourceAppendId":"$STORED"}""",
            SourceConflict(null) to "{}",
        ).forEach { (conflict, json) ->
            val reply = ForwardReply(sourceConflict = conflict)
            val written = ClusterCodec.encode(reply)
            val tree = ClusterCodec.mapper.readTree(written)
            tree.get("sourceConflict").toString().assert().isEqualTo(json)
            tree.get("result").isNull.assert().isTrue()
            tree.get("refused").isNull.assert().isTrue()
            ClusterCodec.decodeReply(written).assert().isEqualTo(reply)
            // The codec writes what Jackson does, and reads past a member a later release adds.
            ClusterCodec.mapper.readTree(ClusterCodec.mapper.writeValueAsBytes(reply)).assert().isEqualTo(tree)
            (tree.get("sourceConflict") as ObjectNode).putArray("later").add(1)
            ClusterCodec.decodeReply(ClusterCodec.mapper.writeValueAsBytes(tree)).assert().isEqualTo(reply)
        }
        val refusal = ClusterCodec.mapper.readTree(ClusterCodec.encode(ForwardReply.refused(Refusal.NOT_OWNER)))
        refusal.has("sourceConflict").assert().isFalse()
        listOf(""""text"""", "[]", """{"storedSourceAppendId":5}""").forEach { malformed ->
            assertThrows<MismatchedInputException> {
                ClusterCodec.decodeReply("""{"format":1,"sourceConflict":$malformed}""".toByteArray())
            }
        }
        ClusterCodec.decodeReply("""{"format":1,"refused":"not-owner","sourceConflict":null}""".toByteArray())
            .assert().isEqualTo(ForwardReply.refused(Refusal.NOT_OWNER))
    }

    /** As on a stream, a void and an append's outcome: a blank one would name no commit to the operator who reads it. */
    @Test
    fun `a conflict's stored source is never blank, neither made nor read`() {
        listOf("", "  ").forEach { blank ->
            assertThrows<IllegalArgumentException> { SourceConflict(blank) }
                .message.assert().contains("storedSourceAppendId is never blank")
            val reply = """{"format":1,"sourceConflict":{"storedSourceAppendId":"$blank"}}"""
            assertThrows<MismatchedInputException> { ClusterCodec.decodeReply(reply.toByteArray()) }
                .message.assert().contains("storedSourceAppendId is never blank")
        }
        SourceConflict(null).storedSourceAppendId.assert().isNull()
    }

    @Test
    fun `a reply holds exactly one of a result, a refusal and a conflict`() {
        listOf<() -> ForwardReply>(
            { ForwardReply() },
            { ForwardReply(refused = Refusal.NOT_OWNER, sourceConflict = SourceConflict(STORED)) },
        ).forEach { assertThrows<IllegalArgumentException> { it() } }
        assertThrows<MismatchedInputException> {
            ClusterCodec.decodeReply("""{"format":1,"refused":"not-owner","sourceConflict":{}}""".toByteArray())
        }
    }

    /** A deposit as a timer sends one, naming [source]. */
    private fun wire(source: String?): CommandWire = CommandWire(
        type = "$CONTEXT.account.Deposit",
        id = REQUEST,
        requestId = REQUEST,
        ref = TestNode.ref("acc-1"),
        body = ClusterCodec.mapper.readTree("""{"amount":1}"""),
        headers = SCHEDULE.headers(),
        sourceAppendId = source,
    )

    private val model = aggregate<Account>(CONTEXT, "account") {
        initial { Account() }
        decide<Deposit>(Creation.ALLOWED) { _, body -> Decision.events(Deposited(body.amount)) }
        evolve<Deposited> { balance += it.amount }
    }

    private fun read(wire: CommandWire): Command<*> = (ClusterCodec.command(model, wire) as WireCommand.Of).command

    @Test
    fun `a command's source goes through the topic's form and the forward's, and is absent when it has none`() {
        listOf(SENT, null).forEach { source ->
            val wire = wire(source)
            val topic: JsonNode = ClusterCodec.mapper.valueToTree(wire)
            topic.path("sourceAppendId").run { if (isMissingNode) null else stringValue() }.assert().isEqualTo(source)
            ClusterCodec.mapper.treeToValue(topic, CommandWire::class.java).assert().isEqualTo(wire)

            val forwarded = ClusterCodec.encode(ForwardCommand(command = wire, deadline = 5L))
            ClusterCodec.mapper.readTree(forwarded).get("command").has("sourceAppendId").assert()
                .isEqualTo(source != null)
            val decoded = ClusterCodec.decodeCommand(forwarded).command
            decoded.sourceAppendId.assert().isEqualTo(source)
            read(decoded).sourceAppendId.assert().isEqualTo(source)
            wire.copyWith(id = "c-2").sourceAppendId.assert().isEqualTo(source)
            wire.toString().assert().contains("sourceAppendId=$source")
        }
        val command = Command("c-1", "r-1", TestNode.ref("acc-1"), Deposit(), sourceAppendId = SENT)
        ClusterCodec.wire(model, command).sourceAppendId.assert().isEqualTo(SENT)
        ClusterCodec.wireForForward(model, command).sourceAppendId.assert().isEqualTo(SENT)
    }

    /** Only a timer sends one: whoever else could would choose what its command is compared with. */
    @Test
    fun `a record that is not as a timer writes it loses its source, and a blank one is malformed on any`() {
        val caller = CallerWire.of(Caller.of(tenantId = "t", scope = Scope("clerk"), subject = "clerk"))
        // Each differs from a timer's in what it names alone.
        val others = mapOf<String, (CommandWire) -> CommandWire>(
            "a caller" to { it.copyWith(caller = caller) },
            "relayed" to { it.copyWith(relayed = true) },
            "a caller's, relayed" to { it.copyWith(caller = caller, relayed = true) },
            "a receipt awaited" to { it.copyWith(replyTo = ReplyTo("sales", "OrderSaga.onPlaced", it.ref, 1, 0)) },
            "a request id any producer may give" to { it.copyWith(id = "r-1", requestId = "r-1") },
            "an id that is not its request's" to { it.copyWith(id = "c-1") },
            "an id the framework gives, not its request's" to { it.copyWith(id = "$REQUEST-1") },
            "no headers" to { it.copyWith(headers = emptyMap()) },
            "headers of no schedule" to { it.copyWith(headers = mapOf("app_id" to "web")) },
            "a schedule that says no due time" to { it.copyWith(headers = it.headers - ScheduleContext.DUE) },
        )
        read(wire(SENT)).sourceAppendId.assert().isEqualTo(SENT)
        others.forEach { (case, other) ->
            other(wire(SENT)).admittedSource().assert().describedAs(case).isNull()
            read(other(wire(SENT))).sourceAppendId.assert().describedAs(case).isNull()
        }
        val timers: (CommandWire) -> CommandWire = { it }
        val records = others + ("a timer's" to timers)
        listOf("", "  ").forEach { blank ->
            records.forEach { (case, written) ->
                val malformed = ClusterCodec.command(model, written(wire(blank))) as WireCommand.Malformed
                malformed.error.code.assert().describedAs(case).isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
                malformed.error.message.assert().describedAs(case).contains("sourceAppendId")
            }
        }
    }

    private companion object {
        const val SENT = "019a00d8-cc18-7c5e-9b3a-4f1d2e6a8c07"
        const val STORED = "019a00d8-ce80-7c5e-9b3a-4f1d2e6a8c07"

        /** A request id as a timer's firing has one, and the schedule it is sent for. */
        const val REQUEST = "wow:a399eccc-2057-35c7-8e94-062ee689cafc"
        val SCHEDULE = ScheduleContext("sales.order/t/o-1#deposit@1", "deposit", 1, 0)
    }
}
