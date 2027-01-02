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

import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.kernel.RefusedCommand
import me.ahoo.wow.runtime.admission.CommandBodies
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.Decoded
import me.ahoo.wow.runtime.admission.Undecodable
import me.ahoo.wow.runtime.admission.error
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.wait.WaitContext
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonToken
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.ObjectReader
import tools.jackson.databind.exc.MismatchedInputException
import tools.jackson.databind.json.JsonMapper

/**
 * A message between the nodes of a service of a format this node does not read ([ClusterCodec]): its reader refuses it
 * rather than guess at it.
 */
@InternalWowApi
class UnknownFormatException(message: String) : IllegalArgumentException(message)

/**
 * Reads and writes the messages between the nodes of a service as JSON: the cluster channel's
 * [ForwardCommand] and [ForwardReply], and the [WaitSignal] a node sends to the origin of a wait,
 * reading leniently: unknown fields are ignored at every level, and an unknown status, stage or function kind of a
 * result is read as `UNKNOWN` ([WowJson.peerReaderBuilder]), so a node of the minor version before reads a newer one's
 * and overflowing numeric exponents fail as malformed JSON on every Jackson minor (#11207).
 * A command's body is the domain's, not the message's: [wire] writes it with exactly what its class reads
 * ([CommandBodyJson]); [command] reads one that comes from outside its context as admission reads a port's, strictly,
 * but for a property it lacks that holds `null`, which is absent ([command] says where not); [storedCommand] reads the context's own stored one as
 * its stored events are read.
 *
 * Each reader compares the formats a message carries, its own and its results' ([CommandResult.format]), with the one
 * this node writes, and refuses a message of another with an [UnknownFormatException]: a later format is a change this
 * node cannot read, and reading it as format 1 would act on what it misreads. The comparison is of integers already
 * read, nothing more on the path of a forward or a signal.
 *
 * **Adjacent-minor wire rule (#8637)**: nodes of `10.N` and `10.N+1` of one service run side by side during a rolling
 * upgrade, and services of adjacent minors call each other; patch versions of one minor interoperate. The wire stays
 * `@InternalWowApi`, never a documented public API, and evolves additively within 10.x:
 * - every new member is optional (older readers ignore it, newer readers define its behaviour when absent);
 * - a defaulted member is never written as `null`;
 * - a removal or a change of meaning takes two minors (readers first, writers in the next);
 * - a refusal always means "not run";
 * - routes and header names are only added within 10.x.
 *
 * The mapper is Wow's ([WowJson]): it registers a fixed set of modules, the Kotlin module only, and
 * never discovers others on the class path, since the wire form is the protocol and must not depend on what a host
 * happens to bring; and it keeps every number exact, so a forwarded command's body reaches its owner with `2.50`
 * as `2.50`.
 */
@InternalWowApi
object ClusterCodec {
    internal val mapper: JsonMapper = WowJson.peerReaderBuilder()
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .build()

    /**
     * Dedicated message mapper for cluster wire envelopes and signals: keeps [mapper] untouched for command admission,
     * rejects trailing content, and rejects `null` elements inside non-null wire collections/maps (leaving
     * [ErrorInfo.extensions] nullable).
     */
    private val messageMapper: JsonMapper = mapper.rebuild()
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .addMixIn(CommandResult::class.java, CommandResultMixIn::class.java)
        .addMixIn(ForwardReply::class.java, ForwardReplyMixIn::class.java)
        .addMixIn(ErrorInfo::class.java, ErrorInfoMixIn::class.java)
        .addMixIn(CommandWire::class.java, CommandWireMixIn::class.java)
        .addMixIn(Transport::class.java, TransportMixIn::class.java)
        .addMixIn(WaitContext::class.java, WaitContextMixIn::class.java)
        .addMixIn(ClusterMembers::class.java, ClusterMembersMixIn::class.java)
        .build()

    private val forwardCodec = ForwardCodec(messageMapper)
    private val replyWriter = messageMapper.writerFor(ForwardReply::class.java)
    private val replyReader = messageMapper.readerFor(ForwardReply::class.java)
    private val signalWriter = messageMapper.writerFor(WaitSignal::class.java)
    private val signalReader = messageMapper.readerFor(WaitSignal::class.java)
    private val signalItemReader = signalReader.without(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    private val signalsWriter = messageMapper.writerFor(
        messageMapper.typeFactory.constructCollectionType(List::class.java, WaitSignal::class.java),
    )
    private val membersWriter = messageMapper.writerFor(ClusterMembers::class.java)
    private val membersReader = messageMapper.readerFor(ClusterMembers::class.java)
    private val parkedWriter = messageMapper.writerFor(ParkedNotification::class.java)
    private val parkedReader = messageMapper.readerFor(ParkedNotification::class.java)

    fun encode(message: ForwardCommand): ByteArray = forwardCodec.encode(message)

    fun encode(message: ForwardReply): ByteArray = replyWriter.writeValueAsBytes(message)

    /** The forward [bytes] hold; an [UnknownFormatException] when it is of another format. */
    fun decodeCommand(bytes: ByteArray): ForwardCommand = forwardCodec.decode(bytes).also {
        readable("A forward", it.format, ForwardCommand.FORMAT)
    }

    /** The reply [bytes] hold; an [UnknownFormatException] when it, or one of its results, is of another format. */
    fun decodeReply(bytes: ByteArray): ForwardReply =
        readNonNull(replyReader, bytes, ForwardReply::class.java).also { reply ->
            readable("A forward's reply", reply.format, ForwardReply.FORMAT)
            reply.result?.let { readable(it) }
            reply.reached.forEach { readable(it) }
        }

    fun encode(members: ClusterMembers): ByteArray = membersWriter.writeValueAsBytes(members)

    /** The cluster members [bytes] hold; an [UnknownFormatException] when it is of another format. */
    fun decodeMembers(bytes: ByteArray): ClusterMembers =
        readNonNull(membersReader, bytes, ClusterMembers::class.java).also {
            readable("A cluster member list", it.format, ClusterMembers.FORMAT)
        }

    fun encode(notification: ParkedNotification): ByteArray = parkedWriter.writeValueAsBytes(notification)

    /** The parked notification [bytes] hold; an [UnknownFormatException] when it is of another format. */
    fun decodeParked(bytes: ByteArray): ParkedNotification =
        readNonNull(parkedReader, bytes, ParkedNotification::class.java).also {
            readable("A parked notification", it.format, ParkedNotification.FORMAT)
        }

    fun encode(signal: WaitSignal): ByteArray = signalWriter.writeValueAsBytes(signal)

    /** The signal [bytes] hold; an [UnknownFormatException] when it, or its result, is of another format. */
    fun decodeSignal(bytes: ByteArray): WaitSignal =
        readable(readNonNull(signalReader, bytes, WaitSignal::class.java))

    /**
     * A batch of signals to one node, a JSON array of what [encode] writes for each, which every node of this version
     * reads. A batch a node refuses as malformed is sent again one signal a request, once, so that a signal it cannot
     * read costs only itself (`HttpSignalSender`).
     */
    fun encodeSignals(signals: List<WaitSignal>): ByteArray = signalsWriter.writeValueAsBytes(signals)

    /**
     * The signals of a request body: one signal ([encode]) or a batch ([encodeSignals]); an [UnknownFormatException]
     * when one of them, or its result, is of another format.
     */
    fun decodeSignals(bytes: ByteArray): List<WaitSignal> =
        messageMapper.createParser(bytes).use { parser ->
            val signals = when (parser.nextToken()) {
                JsonToken.START_ARRAY -> buildList {
                    while (parser.nextToken() != JsonToken.END_ARRAY) {
                        if (parser.currentToken() != JsonToken.START_OBJECT) {
                            throw MismatchedInputException.from(
                                parser,
                                WaitSignal::class.java,
                                "Expected a WaitSignal object.",
                            )
                        }
                        add(signalItemReader.readValue<WaitSignal>(parser))
                    }
                }

                JsonToken.START_OBJECT -> listOf(signalItemReader.readValue<WaitSignal>(parser))

                else -> throw MismatchedInputException.from(
                    parser,
                    WaitSignal::class.java,
                    "Expected a WaitSignal object or JSON array.",
                )
            }
            if (parser.nextToken() != null) {
                throw MismatchedInputException.from(
                    parser,
                    WaitSignal::class.java,
                    "Unexpected trailing content after WaitSignal.",
                )
            }
            signals
        }.onEach { readable(it) }

    private fun <T : Any> readNonNull(reader: ObjectReader, bytes: ByteArray, type: Class<T>): T =
        reader.readValue<T?>(bytes)
            ?: throw MismatchedInputException.from(
                null,
                type,
                "Expected a JSON object for ${type.simpleName}, got null.",
            )

    private interface CommandResultMixIn {
        @get:JsonSetter(contentNulls = Nulls.FAIL)
        val results: Map<String, Any>

        @get:JsonSetter(contentNulls = Nulls.FAIL)
        val derived: List<String>

        @get:JsonSetter(contentNulls = Nulls.FAIL)
        val pending: List<Hop>
    }

    private interface ForwardReplyMixIn {
        @get:JsonSetter(contentNulls = Nulls.FAIL)
        val reached: List<CommandResult>
    }

    private interface ErrorInfoMixIn {
        @get:JsonSetter(contentNulls = Nulls.FAIL)
        val violations: List<Violation>
    }

    private interface CommandWireMixIn {
        @get:JsonSetter(contentNulls = Nulls.FAIL)
        val headers: Map<String, String>
    }

    private interface TransportMixIn {
        @get:JsonSetter(contentNulls = Nulls.FAIL)
        val trace: Map<String, String>
    }

    private interface WaitContextMixIn {
        @get:JsonSetter(contentNulls = Nulls.FAIL)
        val remaining: List<Hop>
    }

    private interface ClusterMembersMixIn {
        @get:JsonSetter(contentNulls = Nulls.FAIL)
        val members: List<ClusterMembers.NodeEndpoint>
    }

    private fun readable(signal: WaitSignal): WaitSignal = signal.also {
        readable("A wait signal", it.format, WaitSignal.FORMAT)
        readable(it.result)
    }

    private fun readable(result: CommandResult): Unit =
        readable("A command result", result.format, CommandResult.FORMAT)

    private fun readable(what: String, format: Int, read: Int) {
        if (format != read) {
            throw UnknownFormatException("$what is of format $format; this node reads format $read.")
        }
    }

    /** [command], a command of [model], in its wire form. */
    fun wire(model: AggregateModel<*>, command: Command<*>): CommandWire {
        val type = if (command.body is RefusedCommand) {
            RefusedCommand.WIRE_TYPE
        } else {
            model.commandType(command.body.javaClass).name
        }
        return wire(type, command)
    }

    /**
     * [command], a command of [model], in its wire form for inter-node forwarding: serializes the body directly to JSON
     * text with [CommandBodyJson.text] without constructing an intermediate `JsonNode` DOM tree.
     */
    internal fun wireForForward(model: AggregateModel<*>, command: Command<*>): CommandWire {
        val body = command.body
        val (type, rawBodyText) = if (body is RefusedCommand) {
            RefusedCommand.WIRE_TYPE to mapper.writeValueAsString(body)
        } else {
            model.commandType(body.javaClass).name to CommandBodyJson.text(body)
        }
        return CommandWire.fromRawText(
            type = type,
            id = command.id,
            requestId = command.requestId,
            ref = command.ref,
            rawBodyText = rawBodyText,
            expectedVersion = command.expectedVersion,
            scope = command.scope,
            headers = command.headers,
            causation = command.causation,
            operator = command.operator,
            caller = command.caller?.let(CallerWire::of),
            assigned = command.assigned,
            decidedAt = command.decidedAt,
            sourceAppendId = command.sourceAppendId,
        )
    }

    /**
     * [command], of the command type named [type], in its wire form, with the [replyTo] of a rejection, sent for the
     * [actingTenant] ([CommandWire.actingTenant]), the [target] its caller's request named ([CommandWire.target]),
     * [relayed] when a relaying node writes it for a caller's request ([CommandWire.relayed]). Its body is written with
     * exactly what its class reads ([CommandBodyJson]): a write-only property in, a computed one out, a `null` as
     * `null` (#7534, #7574).
     */
    fun wire(
        type: String,
        command: Command<*>,
        replyTo: ReplyTo? = null,
        actingTenant: String? = null,
        target: TargetScope? = null,
        relayed: Boolean = false,
    ): CommandWire =
        CommandWire(
            type = type,
            id = command.id,
            requestId = command.requestId,
            ref = command.ref,
            body = CommandBodyJson.tree(command.body),
            expectedVersion = command.expectedVersion,
            scope = command.scope,
            headers = command.headers,
            causation = command.causation,
            operator = command.operator,
            replyTo = replyTo,
            caller = command.caller?.let(CallerWire::of),
            actingTenant = actingTenant,
            target = target,
            relayed = relayed,
            assigned = command.assigned,
            decidedAt = command.decidedAt,
            sourceAppendId = command.sourceAppendId,
        )

    /** How a command's body is read: as admission reads a port's ([CommandBodies]), but for an unknown `null`. */
    private val bodies = CommandBodies(mapper, unknownNullIsAbsent = true)

    /**
     * The command [wire] holds, its body read as [model]'s command type of that name by the rule admission reads a
     * port's body with ([CommandBodies.decode]): a property the type does not have, or a value it cannot take, refuses
     * it ([WireCommand.Malformed], with the error a port refuses it with). A body that reaches the context from
     * outside it, on its command topic or in a forward from another node, is input, and the owner of the command type
     * refuses what it does not declare, as on its ports (#7303). A property the type does not have that holds `null` is
     * absent, at every depth ([CommandBodies]) (#7534, #10484): the body was written by a node from an object
     * whose class has the property, or read by a port with such a class, and the `null` gives nothing this node's class
     * could keep; a port, where it can be a client's misspelt "clear it", refuses it. [WireCommand.UnknownType] when the
     * model has no command type of that name. One read of the tree: the reader differs from [mapper]'s in refusing an
     * unknown property, but for one that holds `null`.
     */
    fun command(model: AggregateModel<*>, wire: CommandWire): WireCommand {
        if (wire.type == RefusedCommand.WIRE_TYPE) {
            return refusedCommand(wire)
        }
        return model.findCommandType(wire.type)?.let { command(it, wire) } ?: WireCommand.UnknownType
    }

    /** Reads a forwarded [RefusedCommand] leniently so newer fields are ignored across rolling upgrades. */
    private fun refusedCommand(wire: CommandWire): WireCommand.Read {
        val raw = wire.rawBytes()
        val body = try {
            if (raw != null) {
                mapper.readValue(raw, RefusedCommand::class.java)
            } else {
                mapper.treeToValue(wire.body, RefusedCommand::class.java)
            }
        } catch (malformed: JacksonException) {
            val message = "The body is not a ${RefusedCommand.WIRE_TYPE}: ${FailureReasons.DEFAULT.reasonOf(malformed)}"
            return WireCommand.Malformed(ErrorInfo(FrameworkCodes.COMMAND_MALFORMED, message))
        }
        return built(wire, body)
    }

    /**
     * The command [wire] holds, its body read as [type], the command type its name resolves to, by the rule [command]
     * reads it with: for a reader that decides something of the record before its body is read
     * ([me.ahoo.wow.runtime.command.CommandIntake]).
     */
    fun command(type: CommandType, wire: CommandWire): WireCommand.Read {
        val raw = wire.rawBytes()
        val body = if (raw != null) CommandBody.Bytes(raw) else CommandBody.Tree(wire.body)
        bodies.bodyProblem(body)?.let { return WireCommand.Malformed(ErrorInfo(FrameworkCodes.COMMAND_MALFORMED, it)) }
        return when (val read = bodies.decode(body, type.type)) {
            is Decoded -> built(wire, read.value)
            is Undecodable -> WireCommand.Malformed(read.error(type.name))
        }
    }

    /**
     * The command [wire] holds with [body], or [WireCommand.Malformed] when a type it is built into refuses one of its
     * fields: the command's own (a blank id, request id or source, a negative expected version) or its caller's (#8089). The
     * sender's mistake, which no retry mends, refused with that type's own message: the rules stay the types', so one
     * they gain is refused here too. Only the building is caught.
     */
    private fun built(wire: CommandWire, body: Any): WireCommand.Read {
        val command = try {
            commandOf(wire, body)
        } catch (refused: IllegalArgumentException) {
            val message = refused.message ?: "Its fields are refused."
            return WireCommand.Malformed(ErrorInfo(FrameworkCodes.COMMAND_MALFORMED, message))
        }
        return WireCommand.Of(command)
    }

    /**
     * The command [wire] holds when it is [model]'s context's own stored data, its body read leniently: a timer's
     * command to an aggregate of its own context, whose body that context wrote at schedule time from its own command
     * object, perhaps by an earlier release. It is read as the context reads its stored events, a property the command
     * type no longer has dropped: nothing else could be meant by it, a stored schedule has no upgrade hook, and refusing
     * it would lose the scheduled work. A primitive a Java creator takes that the body leaves out is refused, on every
     * Jackson minor, as a stored event's is (#7760): the timer is retried, then parked. The same read drops a property a
     * later release added, since a stored command carries no revision: a node of the earlier release that fires a
     * schedule a newer node stored decides the command without that value, and it commits (#7722). A body from outside
     * the context is input, read by [command]; a timer's command to another context is sent there and read by its
     * intake. Null when the model has no command type of the name.
     */
    fun storedCommand(model: AggregateModel<*>, wire: CommandWire): Command<*>? {
        val type = model.findCommandType(wire.type) ?: return null
        return commandOf(wire, mapper.treeToValue(wire.body, type.type))
    }

    private fun commandOf(wire: CommandWire, body: Any): Command<*> {
        // Blank is malformed on every record, those whose source is dropped included.
        require(wire.sourceAppendId?.isBlank() != true) { "A command's sourceAppendId is never blank." }
        return Command(
            id = wire.id,
            requestId = wire.requestId,
            ref = wire.ref,
            body = body,
            expectedVersion = wire.expectedVersion,
            scope = wire.scope,
            headers = wire.headers,
            causation = wire.causation,
            operator = wire.operator,
            caller = wire.caller?.caller(),
            assigned = wire.assigned,
            decidedAt = wire.decidedAt,
            sourceAppendId = wire.admittedSource(),
        )
    }
}

/** What [ClusterCodec.command] reads from a [CommandWire]. */
@InternalWowApi
sealed interface WireCommand {
    /** What reading the body of a command type the model has gives: [Of] or [Malformed]. */
    @InternalWowApi
    sealed interface Read : WireCommand

    /** The command, its body read as its command type. */
    @InternalWowApi
    class Of(val command: Command<*>) : Read

    /** The model has no command type of the wire's name: a sender's mistake, or a contract newer than this node's. */
    @InternalWowApi
    data object UnknownType : WireCommand

    /**
     * The body is not of its command type: a property the type does not have, or a value it cannot take. [error] is
     * what admission refuses such a body with on a port: `wow.command.malformed`, its violation naming the property.
     * Or a field the command or its caller refuses (#8089): `wow.command.malformed` with that type's message.
     */
    @InternalWowApi
    class Malformed(val error: ErrorInfo) : Read
}
