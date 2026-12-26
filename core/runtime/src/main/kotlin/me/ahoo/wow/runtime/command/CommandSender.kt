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

import kotlinx.coroutines.currentCoroutineContext
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.NodeTopics
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.spi.SystemCommandGroups
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.observation.trace
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TopicProducer
import me.ahoo.wow.spi.wait.WaitContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Sends commands to the command topics of other contexts: how a saga's
 * command reaches an aggregate of a context outside its own.
 *
 * - **Type**: the command's full type name (`ctx.agg.Command`) is the one the [contracts] give its class
 *   ([ContractDirectory.commandTypeOf] of the schema `#/$defs/<binary name>`): the target's Manifest,
 *   or a peer's contract, which reaches the service in the jar of the context's api module; a class several
 *   aggregates decide is named on the command's. A class no Manifest declares, or one of another aggregate than the
 *   command's, fails the send.
 * - **Topic and partition**: `wow.<ctx>.commands` after the prefix ([SourceTopics.commandsOf]), in the partition the
 *   log's [Partitioner] gives the aggregate among the topic's partitions, which the target keeps equal to its log's,
 *   so the owner of the aggregate's log partition reads it; a creation that names no aggregate goes
 *   by its request instead ([CommandMessages.laneOf]), and the intake that reads it forwards it to the
 *   owner of the id it assigns. The partition count is read once per topic; a topic without partitions, or with a count
 *   no log has ([Partitioner.isValidPartitions]), so no command topic its context reads, fails the send, and its count
 *   is read again at the next.
 * - **Durable ACCEPTED**: [send] returns once the broker has acknowledged the message; it throws when
 *   it has not, and the caller retries with the same command, which the target does not decide twice.
 * - **Trace**: the message carries the trace the sender runs in, which the target's intake continues.
 */
@InternalWowApi
class CommandSender(private val contracts: ContractDirectory, private val topics: SourceTopics) {
    private val producer: TopicProducer = requireNotNull(topics.producer) { "Commands are sent through a producer." }
    private val partitions = ConcurrentHashMap<String, Int>()

    /** The command topic of [context], where its commands are sent. */
    fun topicOf(context: String): String = topics.commandsOf(context)

    /**
     * Sends [command] to its context's command topic, with [wait] and the [replyTo] of a rejection, sent for the
     * [actingTenant] ([CommandWire.actingTenant]).
     */
    suspend fun send(
        command: Command<*>,
        wait: WaitContext? = null,
        replyTo: ReplyTo? = null,
        actingTenant: String? = null,
    ) = send(ClusterCodec.wire(typeOf(command), command, replyTo, actingTenant), wait)

    /**
     * Sends [commands], each with the [ReplyTo] of its receipt, to their contexts' command topics, with [wait], sent for
     * the [actingTenant] ([CommandWire.actingTenant]): those of one topic as one batch, in their order, so the commands
     * to one aggregate keep theirs in its partition. Returns once the broker has acknowledged every batch; throws when
     * it has not acknowledged one.
     */
    suspend fun sendAll(
        commands: List<Pair<Command<*>, ReplyTo?>>,
        wait: WaitContext?,
        actingTenant: String?,
    ) {
        val trace = currentCoroutineContext().trace
        commands.groupBy { (command) -> topics.commandsOf(command.ref.type.context) }.forEach { (topic, batch) ->
            val count = partitionsOf(topic)
            producer.send(
                topic,
                batch.map { (command, replyTo) ->
                    val wire = ClusterCodec.wire(typeOf(command), command, replyTo, actingTenant)
                    CommandMessages.command(wire, count, wait, trace)
                },
            )
        }
    }

    /**
     * Sends [wire], a command already in its wire form and named (a timer's), to its context's command
     * topic, with [wait].
     */
    suspend fun send(wire: CommandWire, wait: WaitContext? = null) {
        val topic = topics.commandsOf(wire.ref.type.context)
        val trace = currentCoroutineContext().trace
        producer.send(topic, CommandMessages.command(wire, partitionsOf(topic), wait, trace))
    }

    /** Where the id of an aggregate of [type] comes from, as its contract says; null for a type of no contract. */
    internal fun idSourceOf(type: AggregateType): AggregateIdSource? = contracts.aggregateOf(type)?.idSource

    /**
     * The full type name of [command], as the contracts give its class; a system command a saga sends by its system
     * name ([SystemCommandGroups.SENT_BY_A_SAGA]): a lifecycle one or a schedule's `wow.schedule.SetSchedule` or
     * `CancelSchedule`, which every aggregate decides, or a ledger's `wow.ledger.*`, which the target's intake runs. A
     * job or rebuild command is none a saga sends, and fails the send saying so.
     */
    fun typeOf(command: Command<*>): String {
        val type = command.body.javaClass
        SystemCommandGroups.SENT_BY_A_SAGA.nameOf(type)?.let { return it }
        SystemCommandGroups.ALL.nameOf(type)?.let { name ->
            error(
                "$name is a command of ${command.ref.type.context}'s built-in aggregates, which a saga does not send: " +
                    "its service takes it from its own routes.",
            )
        }
        // A class several aggregates decide is named on the aggregate it is sent to.
        contracts.commands.commandTypeOf(command.ref.type.toString(), type)?.let { return it }
        val named = checkNotNull(contracts.commandTypeOfClass(type.name)) {
            "No Manifest of the service or its peers declares the command ${type.name} sent to ${command.ref}: depend " +
                "on the api module of ${command.ref.type.context}, whose jar carries its contract."
        }
        error("${type.name} is the command $named, not one of ${command.ref.type}, the aggregate it is sent to.")
    }

    /** Resolves and caches the partition count of [topic] before encoding or publishing commands. */
    internal suspend fun partitionCountOf(topic: String): Int = partitionsOf(topic)

    /** Encodes [command] of resolved [commandType] into a [TopicMessage] without contacting the broker. */
    @Suppress("LongParameterList")
    internal fun encodeMessage(
        commandType: String,
        command: Command<*>,
        replyTo: ReplyTo?,
        actingTenant: String?,
        partitionCount: Int,
        trace: Map<String, String>,
    ): TopicMessage {
        val wire = ClusterCodec.wire(commandType, command, replyTo, actingTenant)
        return CommandMessages.command(
            wire,
            Partitioner.partitionOf(CommandMessages.laneOf(wire), partitionCount),
            wait = null,
            trace = trace,
        )
    }

    /** Publishes already-encoded [messages] to [topic] and waits for broker acknowledgment. */
    internal suspend fun publish(topic: String, messages: List<TopicMessage>) {
        producer.send(topic, messages)
    }

    private suspend fun partitionsOf(topic: String): Int = partitions[topic] ?: topics.source.partitions(topic).size
        .also { count ->
            check(count > 0) { "Topic $topic has no partitions: its context creates it with its log's." }
            check(Partitioner.isValidPartitions(count)) {
                "Topic $topic has $count partitions, which no log has (a power of two up to ${Partitioner.SLOTS})" +
                    "${NodeTopics.autoCreateHint(count)}: its context creates it with its log's."
            }
            partitions[topic] = count
        }
}
