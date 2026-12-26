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

package me.ahoo.wow.runtime.matrix

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.CommandGateway
import me.ahoo.wow.runtime.admission.CommittedRequests
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.cluster.Account
import me.ahoo.wow.runtime.cluster.CONTEXT
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.FROZEN_LEASES
import me.ahoo.wow.runtime.cluster.Hrw
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.cluster.SERVICE
import me.ahoo.wow.runtime.cluster.TestCluster
import me.ahoo.wow.runtime.cluster.TestNode
import me.ahoo.wow.runtime.cluster.accountManifest
import me.ahoo.wow.runtime.cluster.fastOptions
import me.ahoo.wow.runtime.command.CommandIntake
import me.ahoo.wow.runtime.command.CommandMessages
import me.ahoo.wow.runtime.command.SALES_SERVICE
import me.ahoo.wow.runtime.command.orderModel
import me.ahoo.wow.runtime.command.peer
import me.ahoo.wow.runtime.command.salesManifest
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.RetryPolicy
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.timer.ContextTimerFirer
import me.ahoo.wow.runtime.timer.TimerLoop
import me.ahoo.wow.runtime.timer.TimerOptions
import me.ahoo.wow.runtime.timer.TimerRunner
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.transport.EnvelopeCodec
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * One cell of the command half: [row]'s command, built by a sender of the [column]'s sender version, along the
 * column's path to a receiver of its receiver version, end to end through the production code on fresh nodes. The
 * answer is what the receiver did: committed, with or without each value the sender gave, or refused or parked
 * visibly, or nothing at all.
 */
class CommandCell(private val row: CommandRow, private val column: CommandColumn) {
    /** What the receiver's decide function took, the command's body as it read it. */
    private val received = CopyOnWriteArrayList<Any>()

    /** What the sender's own decide function took, when it ran the command itself. */
    private val ranHere = CopyOnWriteArrayList<Any>()

    suspend fun answer(): CommandAnswer = when (column.path) {
        CommandPath.FORWARD -> onCluster { one, _, id, sent -> of(forward(one, id, sent), sent) }
        CommandPath.TOPIC -> onCluster { _, two, id, sent -> throughIntake(two, receiverModel(), id, sent) }
        CommandPath.REROUTE -> onCluster { one, _, id, sent -> throughIntake(one, senderModel(), id, sent) }
        CommandPath.SCHEDULE -> onCluster { _, two, id, sent -> scheduled(two, id, sent) }
        CommandPath.CLIENT -> onCluster { _, two, id, sent -> of(posted(two, id, sent), sent) }
        CommandPath.RELAY -> relayed()
    }

    private fun receiverModel() = CommandVersions.model(row, column.receiver, received)

    private fun senderModel() = CommandVersions.model(row, column.sender, ranHere)

    /**
     * Runs [cell] on two nodes, node-2 of the receiver's version owning the account the command names: node-1 its
     * sender, node-2 its receiver.
     */
    private suspend fun onCluster(
        cell: suspend (one: TestNode, two: TestNode, id: String, sent: Sent) -> CommandAnswer,
    ): CommandAnswer {
        val cluster = TestCluster(
            options = fastOptions(forwardTimeout = 10.seconds),
            leaseClock = FROZEN_LEASES,
            models = mapOf("node-2" to { _ -> receiverModel() }),
            manifests = mapOf("node-2" to contractOf(column.receiver)),
        )
        try {
            val (one, two) = cluster.start("node-1", "node-2")
            cluster.awaitStable()
            val id = (0 until 64).map { "acc-$it" }.first { owner(cluster, it) == "node-2" }
            return cell(one, two, id, CommandVersions.sent(row, column.sender, id))
        } finally {
            cluster.nodes.values.forEach { it.kill() }
            cluster.close()
        }
    }

    private fun owner(cluster: TestCluster, id: String): String =
        Hrw.owner(cluster.partitionOf(id), cluster.running.map { it.name }, cluster.partitions)!!

    private fun commandOf(id: String, sent: Sent): Command<Any> = Command(
        "c-$id",
        "r-$id",
        TestNode.ref(id),
        sent.body,
        causation = me.ahoo.wow.api.decide.Causation("root-$id", "root-$id"),
        wait = WaitPlan.COMMITTED,
    )

    /** node-1 forwards the sender's command object to node-2, its owner, as a saga's or an admitted command goes. */
    private suspend fun forward(one: TestNode, id: String, sent: Sent): CommandResult =
        one.coordinator.forward(senderModel(), commandOf(id, sent), null).committed

    /**
     * The sender's record of the command on the context's command topic, read by an intake of [node] with [model]:
     * node-2's of the receiver's version (the topic), or node-1's of the sender's, which re-routes it to node-2 (the
     * re-route). A refusal is answered to the reply the record names, as a saga's command is.
     */
    private suspend fun throughIntake(
        node: TestNode,
        model: me.ahoo.wow.kernel.AggregateModel<Account>,
        id: String,
        sent: Sent,
    ): CommandAnswer {
        val topics = InMemoryTopics(1).also { it.create(RECEIPTS, 1) }
        val command = commandOf(id, sent)
        val written = ClusterCodec.wire("$CONTEXT.account.${sent.name}", command, REPLY)
        val partition = Partitioner.partitionOf(command.ref, PARTITIONS)
        val record = CommandMessages.commandOf(EnvelopeCodec.decode(CommandMessages.command(written, partition).value))
        val failure = runCatching {
            CommandIntake(
                CONTEXT,
                listOf(model),
                node.coordinator,
                SourceTopics(topics, "", topics, intake = true),
                admissionOf(),
            ).execute(record, null)
        }.exceptionOrNull()
        if (failure is me.ahoo.wow.api.problem.WowProblemException) {
            return CommandAnswer.Refused(failure.code)
        }
        if (failure != null) throw failure
        val refusal = topics.messages(RECEIPTS).singleOrNull()
            ?.let { CommandMessages.rejectedOf(EnvelopeCodec.decode(it.value)) }
        return when {
            received.isNotEmpty() || ranHere.isNotEmpty() -> committed(sent)
            refusal != null -> CommandAnswer.Refused(refusal.error.code)
            else -> CommandAnswer.Unanswered
        }
    }

    /**
     * A schedule stores the sender's command as it stores one (Wow's JSON, [EventCodec.commandBody]), and a timer of
     * node-2, the receiver's version, fires it to its own aggregate. A schedule that refuses the command refuses it
     * when it is set. The timer is sent by a [TimerRunner] whose firer is a [ContextTimerFirer] of the receiver's model
     * over node-2's coordinator, the pair a node assembles for its timers, so a timer whose command does not read is
     * retried and then parked: the answer is [fired]'s.
     */
    private suspend fun scheduled(two: TestNode, id: String, sent: Sent): CommandAnswer {
        val target = TestNode.ref(id)
        val type = "$CONTEXT.account.${sent.name}"
        val stored = try {
            EventCodec().commandBody(target.type, type, sent.body) { _, _ -> null }
        } catch (refused: IllegalArgumentException) {
            if (refused.message?.contains("is scheduled holding a write-only value") != true) throw refused
            return CommandAnswer.Refused(SCHEDULE_REFUSAL)
        }
        val timer = Timer(
            id = "t-$id",
            owner = target,
            key = "deposit",
            version = 1,
            partition = 0,
            rule = ScheduleRule.At(0),
            dueAt = 0,
            target = target,
            commandType = type,
            body = WowJson.mapper.writeValueAsString(stored),
        )
        return fired(two, timer, sent)
    }

    /**
     * What [timer] came to once a [TimerRunner] of node-2 sent it, retried at most [TIMER_ATTEMPTS] times: committed
     * with every value, refused, or parked, its timer PARKED after its attempts and its target in the failure ledger.
     */
    private suspend fun fired(two: TestNode, timer: Timer, sent: Sent): CommandAnswer {
        val timers = InMemoryTimerStore()
        val ledger = InMemoryFailureLedger()
        val loop = TimerLoop(
            TimerOptions(
                pollInterval = 5.milliseconds,
                retry = RetryPolicy(TIMER_ATTEMPTS, initialBackoff = 10.milliseconds, maxBackoff = 10.milliseconds),
            ),
        )
        val firer = ContextTimerFirer(listOf(receiverModel()), two.coordinator, admissionOf())
        val runner = TimerRunner(CONTEXT, timers, ledger, firer, loop)
        val settled = try {
            timers.put(timer)
            runner.startPartition(timer.partition)
            eventually { timers.find(timer.owner, timer.key)?.status in SETTLED }
            checkNotNull(timers.find(timer.owner, timer.key))
        } finally {
            runner.stop()
            loop.close()
        }
        return when {
            settled.status == TimerStatus.PARKED -> if (
                settled.attempts == TIMER_ATTEMPTS && ledger.parked(runner.parkedSubscription, timer.target) != null
            ) {
                CommandAnswer.Parked
            } else {
                CommandAnswer.Unanswered
            }

            settled.outcome == TimerOutcomes.COMMITTED -> committed(sent)
            received.isEmpty() -> CommandAnswer.Refused("timer: ${settled.outcome}")
            else -> CommandAnswer.Unanswered
        }
    }

    /** The Kotlin client's body ([CommandBodyJson]) of the sender's command, posted to node-2's port. */
    private suspend fun posted(two: TestNode, id: String, sent: Sent): CommandResult {
        val gateway = CommandGateway(
            ModelRegistry(listOf(receiverModel())),
            mapOf(CONTEXT to two.coordinator),
            committed = CommittedRequests.NONE,
            policies = WritePolicies.NONE,
        )
        val request = ServerCommandRequest(
            context = CONTEXT,
            aggregate = "account",
            command = sent.name,
            body = CommandBody.Bytes(CommandBodyJson.bytes(sent.body)),
            caller = CLERK,
            aggregateId = id,
            wait = WaitPlan.COMMITTED,
        )
        return gateway.execute(request)
    }

    /**
     * Another service's gateway, holding the account's contract of the sender's version, relays a client's request for
     * the command to the account's command topic, which the account's intake, of the receiver's version, reads.
     */
    private suspend fun relayed(): CommandAnswer {
        val topics = InMemoryTopics(1).also { it.create(BANK_COMMANDS, PARTITIONS) }
        val channel = LoopbackClusterChannel()
        val nodes = CopyOnWriteArrayList<ServiceNode>()
        val signals = SignalSender { origin, signal, _ ->
            nodes.firstOrNull { it.node == origin.node }?.waits?.signal(
                signal
            )
        }
        val bank = ServiceNode(
            SERVICE,
            "bank-1",
            "bank-1.internal:9090",
            listOf(receiverModel()),
            contractOf(column.receiver),
            InMemoryBackends(PARTITIONS),
            channel,
            remoteSignals = signals,
            options = fastNodeOptions(),
            topics = SourceTopics(topics, "", topics, intake = true),
        )
        val caller = ServiceNode(
            SALES_SERVICE,
            "sales-1",
            "sales-1.internal:9090",
            listOf(orderModel()),
            salesManifest(),
            InMemoryBackends(PARTITIONS),
            channel,
            remoteSignals = signals,
            options = fastNodeOptions(),
            contracts = ContractDirectory(salesManifest(), listOf(peer(contractOf(column.sender)))),
            topics = SourceTopics(topics, "", topics),
        )
        listOf(bank, caller).forEach {
            nodes += it
            channel.bind(it.address, it.forwardHandler)
        }
        try {
            bank.start()
            caller.start()
            val id = "acc-relay"
            val sent = CommandVersions.sent(row, column.sender, id)
            val request = ServerCommandRequest.of(
                CONTEXT,
                "account",
                sent.name,
                CommandBody.of(CommandBodyJson.text(sent.body)),
                caller = CLERK,
                aggregateId = id,
                wait = WaitPlan.COMMITTED.within(10.seconds),
            )
            return of(caller.gateway.execute(request), sent)
        } finally {
            nodes.forEach { it.stop() }
        }
    }

    /**
     * The account's contract of [version] for [row]: its deposit named and read as that version's class, which a
     * service holding it as a peer contract reads a request into, and which a node of its own holds its schema of.
     */
    private fun contractOf(version: Version): Manifest {
        val sent = CommandVersions.sent(row, version, "acc-relay")
        val type = sent.body.javaClass.name
        val manifest = accountManifest()
        return manifest.copyWith(
            contexts = manifest.contexts.map { context ->
                context.copyWith(
                    aggregates = context.aggregates.map { aggregate ->
                        aggregate.copyWith(
                            commands = aggregate.commands.map { command ->
                                if (command.name != "Deposit") return@map command
                                CommandManifest(
                                    sent.name,
                                    aliases = if (sent.name == "Deposit") emptyList() else listOf("Deposit"),
                                    schema = Manifest.schemaRef(type),
                                    creation = CommandVersions.creationOf(row),
                                    // The property the class reads its aggregate's id from, as the compiler writes it.
                                    idProperty = "accountId".takeIf { row == CommandRow.WRITE_ONLY_ID },
                                )
                            },
                        )
                    },
                )
            },
            defs = manifest.defs + (type to mapOf("type" to "object", CLASS_KEYWORD to type)),
        )
    }

    private fun of(result: CommandResult, sent: Sent): CommandAnswer =
        if (result.status == CommandResult.Status.SUCCEEDED) {
            committed(
                sent
            )
        } else {
            CommandAnswer.Refused(result.error!!.code)
        }

    /**
     * The command committed: on the receiver, or, when the receiver refused a type it does not know, on the sender
     * itself; with every value the sender gave, as the deciding class holds it, or without one.
     */
    private fun committed(sent: Sent): CommandAnswer {
        val here = received.isEmpty() && ranHere.size == 1
        val body = (if (here) ranHere else received).singleOrNull()
            ?: throw AssertionError("${row.key} × ${column.key} committed ${received.size} times on the receiver")
        val held = CommandBodyJson.tree(body)
        val given = WowJson.mapper.valueToTree<ObjectNode>(sent.gives)
        val missing = given.properties().map { it.key }.firstOrNull { held.get(it) != given.get(it) }
        return when {
            missing != null -> CommandAnswer.CommittedWithout(missing)
            here -> CommandAnswer.CommittedBySender
            else -> CommandAnswer.Committed
        }
    }

    companion object {
        /** What a schedule answers a command it refuses to store, holding a write-only value that is not null. */
        const val SCHEDULE_REFUSAL = "schedule: a write-only value"
        private const val PARTITIONS = 16

        /** A timer's attempts in the schedule column: one retry, then the park. */
        private const val TIMER_ATTEMPTS = 2
        private val SETTLED = setOf(TimerStatus.FIRED, TimerStatus.PARKED)
        private const val RECEIPTS = "wow.teller.receipts"
        private const val BANK_COMMANDS = "wow.bank.commands"
        private val REPLY = ReplyTo("teller", "Teller.onDeposit", AggregateType("teller", "desk").ref("t", "d-1"), 1)
        private val CLERK = Caller("t", Scope("clerk"), subject = "clerk")
    }
}
