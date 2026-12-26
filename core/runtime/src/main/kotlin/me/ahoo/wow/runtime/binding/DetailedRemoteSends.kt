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

package me.ahoo.wow.runtime.binding

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.command.CommandSender
import me.ahoo.wow.runtime.node.CommandOutcomeStatus
import me.ahoo.wow.runtime.node.TriggeredCommand
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.observation.trace
import me.ahoo.wow.spi.redacted
import me.ahoo.wow.spi.transport.TopicMessage

/**
 * Cross-context send path for [DerivedCommands.executeDetailed]: separates pre-send preparation failures (missing
 * transport, unhosted local context, unknown contract, missing topic partitions, or per-command wire encoding errors ->
 * [FrameworkCodes.COMMAND_FAILED] without blocking valid siblings) from unacknowledged broker sends
 * ([FrameworkCodes.COMMAND_UNKNOWN], since the message may have been written, #10562). Fatal JVM errors and the
 * caller's own cancellation still propagate.
 */
internal object DetailedRemoteSends {
    private val logger = KotlinLogging.logger(DerivedCommands::class.java.name)

    suspend fun sendAll(
        contexts: Set<String>,
        sender: CommandSender?,
        derived: List<Command<*>>,
        remote: List<Int>,
        acting: String,
        replyTo: (Command<*>) -> ReplyTo?,
        record: (Int, TriggeredCommand) -> Unit,
    ) {
        val toSend = ArrayList<ResolvedRemote>(remote.size)
        for (index in remote) {
            val command = derived[index]
            val prepared = prepare(contexts, sender, command)
            if (prepared.failed != null) {
                record(index, prepared.failed)
            } else {
                toSend += ResolvedRemote(index, command, checkNotNull(prepared.type))
            }
        }
        if (toSend.isEmpty()) return
        val transport = checkNotNull(sender)
        toSend.groupBy { it.command.ref.type.context }.forEach { (context, batch) ->
            sendContextBatch(transport, context, batch, acting, replyTo, record)
        }
    }

    private fun prepare(
        contexts: Set<String>,
        sender: CommandSender?,
        command: Command<*>,
    ): PreparedRemote {
        val fallbackType = "${command.ref.type}.${command.body.javaClass.simpleName}"
        if (command.ref.type.context in contexts) {
            val message =
                "A saga derived ${command.id} for ${command.ref}, an aggregate type its context does not have."
            return PreparedRemote(failed = failed(command, fallbackType, FrameworkCodes.COMMAND_FAILED, message))
        }
        if (sender == null) {
            val message = "A saga derived ${command.id} for ${command.ref}, of the context " +
                "${command.ref.type.context}: a command across contexts goes through the command topic, " +
                "and this node has no command transport."
            return PreparedRemote(failed = failed(command, fallbackType, FrameworkCodes.COMMAND_FAILED, message))
        }
        val type = try {
            sender.typeOf(command)
        } catch (failure: IllegalStateException) {
            val message = failure.message ?: "Failed to resolve cross-context command type."
            return PreparedRemote(failed = failed(command, fallbackType, FrameworkCodes.COMMAND_FAILED, message))
        }
        return PreparedRemote(type = type)
    }

    // Pre-send partition lookup, per-command wire encoding, and broker publish each classify failures cleanly (#10562).
    @Suppress("TooGenericExceptionCaught")
    private suspend fun sendContextBatch(
        transport: CommandSender,
        context: String,
        batch: List<ResolvedRemote>,
        acting: String,
        replyTo: (Command<*>) -> ReplyTo?,
        record: (Int, TriggeredCommand) -> Unit,
    ) {
        val topic = transport.topicOf(context)
        val partitionCount = try {
            transport.partitionCountOf(topic)
        } catch (thrown: Throwable) {
            Fatals.fatalIn(thrown)?.let { throw it }
            currentCoroutineContext().ensureActive()
            logger.warn(thrown.redacted()) {
                "Could not resolve partitions for command topic $topic before sending " +
                    "${batch.joinToString { it.command.id }}: ${thrown.javaClass.name}."
            }
            val message = "Could not prepare command topic $topic before sending (${thrown.javaClass.name})."
            batch.forEach { record(it.index, failed(it.command, it.type, FrameworkCodes.COMMAND_FAILED, message)) }
            return
        }
        val trace = currentCoroutineContext().trace
        val encoded = ArrayList<EncodedRemote>(batch.size)
        for (item in batch) {
            val message = try {
                transport.encodeMessage(item.type, item.command, replyTo(item.command), acting, partitionCount, trace)
            } catch (thrown: Throwable) {
                Fatals.fatalIn(thrown)?.let { throw it }
                currentCoroutineContext().ensureActive()
                logger.warn(thrown.redacted()) {
                    "Could not encode derived command ${item.command.id} (${item.type}) on ${item.command.ref} " +
                        "before sending to $topic: ${thrown.javaClass.name}."
                }
                val reason = "Could not encode cross-context command before sending (${thrown.javaClass.name})."
                record(item.index, failed(item.command, item.type, FrameworkCodes.COMMAND_FAILED, reason))
                continue
            }
            encoded += EncodedRemote(item, message)
        }
        if (encoded.isEmpty()) return
        publishBatch(transport, topic, encoded, record)
    }

    // Broker send errors report COMMAND_UNKNOWN because writes may have landed.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun publishBatch(
        transport: CommandSender,
        topic: String,
        encoded: List<EncodedRemote>,
        record: (Int, TriggeredCommand) -> Unit,
    ) {
        val brokerFailure = try {
            transport.publish(topic, encoded.map { it.message })
            null
        } catch (thrown: Throwable) {
            Fatals.fatalIn(thrown)?.let { throw it }
            currentCoroutineContext().ensureActive()
            logger.warn(thrown.redacted()) {
                "Cross-context command batch to topic $topic (${encoded.joinToString { it.item.command.id }}) " +
                    "was not acknowledged: ${thrown.javaClass.name}."
            }
            thrown
        }
        encoded.forEach { (item, _) ->
            val outcome = if (brokerFailure == null) {
                TriggeredCommand(item.command.id, item.type, item.command.ref, CommandOutcomeStatus.SENT)
            } else {
                val message = "The command topic did not acknowledge the command; whether it was written is " +
                    "unknown (${brokerFailure.javaClass.name})."
                failed(item.command, item.type, FrameworkCodes.COMMAND_UNKNOWN, message)
            }
            record(item.index, outcome)
        }
    }

    private fun failed(command: Command<*>, commandType: String, code: String, message: String): TriggeredCommand =
        TriggeredCommand(
            command.id,
            commandType,
            command.ref,
            CommandOutcomeStatus.FAILED,
            error = ErrorInfo(code, message),
        )

    private class PreparedRemote(val type: String? = null, val failed: TriggeredCommand? = null)

    private class ResolvedRemote(val index: Int, val command: Command<*>, val type: String)

    private data class EncodedRemote(val item: ResolvedRemote, val message: TopicMessage)
}
