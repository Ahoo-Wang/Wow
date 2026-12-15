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

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.runtime.admission.CommandBodies
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.Decoded
import me.ahoo.wow.runtime.admission.Undecodable
import me.ahoo.wow.runtime.admission.error
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.log.TransportCodec
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/**
 * A command in its wire form: `{ type, id, requestId, ref, body, expectedVersion, scope, headers,
 * causation, operator, replyTo }`. [type] is the command type's model name, which the receiver reads [body] by; the wait plan
 * does not travel, only a wait context does.
 *
 * [replyTo] is set only on a command a saga sends to another context: where the target sends the receipt of a
 * rejection, and, when it asks for one, of the commit. [operator] is the command's operator (null when omitted or
 * anonymous).
 *
 * [caller] is who sent the command, as admission resolved them ([Command.caller]): the target's access policy compares
 * its claims. A derived command has none, and neither does one a producer wrote without one: under an access policy, a
 * command that is not derived and has no caller is refused. Its claims travel in the cluster channel's requests and
 * stay in the command topic's records for the topic's retention; they are never recorded in the log.
 *
 * [actingTenant] is the tenant its sender sent it for: the caller's, when the caller named no target; the execution's
 * for a saga's command (its commit's, receipt's or job instance's); the scheduling aggregate's for a timer's. The
 * target decides the command's tenant from it and the tenant [ref] names, by the one rule of every path
 * (`TenantPolicy.tenantOf`): a ref naming its acting tenant names none, so a type the target fixes to a tenant is in
 * it. A command without one (a producer's, or a caller's that named its target) names the tenant of its ref.
 *
 * [target] is the target a relayed caller's request named, as it named it (#7676): its tenant, null for none, and its
 * scope, null to keep the caller's own. A relayed command carries its [caller] as the relaying node authenticated it,
 * not moved to where it acts, and the target apart; the service that serves its type admits it again by its own tenant
 * policy and reserved targets, as its port admits that caller. A non-relayed or producer command carries no target and
 * is admitted with its caller as written.
 *
 * [relayed] says that a relaying node wrote it for a caller's request
 * ([me.ahoo.wow.runtime.admission.PeerCommands.relayOf] alone sets it): the target's intake answers such a record for
 * an internal command (`@InternalCommand`) as a command type it does not have, `wow.command.unhandled`, from its
 * command type before its body is read: the topic's counterpart of the 404 its public port gives a path with no route
 * (#7676). Any other command of such a record is authorized there by the target's command authorizers once its caller
 * is admitted, before its body is read, the caller told to be one a calling service vouches for (#7739); a record
 * without the mark, or a marked one that carries no caller, is not authorized there.
 * The service's own records, a topic-routed command, a saga's and the ledger's, are not marked (defaulting to `false`
 * when omitted by an external topic producer), whatever caller they carry.
 *
 * [assigned] is [Command.assigned]: admission chose the id of a creation that named none. A producer that sets it is
 * answered, for a request committed on another aggregate, with that commit, after the reach check, as by naming that
 * aggregate. Optional fields default to `null` or `false` when omitted by a caller or external producer; a `null` for
 * [assigned] or [relayed] makes the record undecodable.
 */
@InternalWowApi
class CommandWire private constructor(
    val type: String,
    val id: String,
    val requestId: String,
    val ref: AggregateRef,
    private var cachedBody: JsonNode?,
    @get:JsonIgnore
    internal val rawBodyBytes: ByteArray?,
    @get:JsonIgnore
    internal val rawBodyText: String?,
    val expectedVersion: Int?,
    val scope: Scope,
    val headers: Map<String, String>,
    val causation: Causation?,
    val operator: Operator?,
    val replyTo: ReplyTo?,
    val caller: CallerWire?,
    val actingTenant: String?,
    val target: TargetScope?,
    val relayed: Boolean,
    val assigned: Boolean,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val decidedAt: Long?,
) {
    @JsonCreator
    constructor(
        @JsonProperty("type") type: String,
        @JsonProperty("id") id: String,
        @JsonProperty("requestId") requestId: String,
        @JsonProperty("ref") ref: AggregateRef,
        @JsonProperty("body") body: JsonNode,
        @JsonProperty("expectedVersion") expectedVersion: Int? = null,
        @JsonProperty("scope") scope: Scope = Scope.NONE,
        @JsonProperty("headers") headers: Map<String, String> = emptyMap(),
        @JsonProperty("causation") causation: Causation? = null,
        @JsonProperty("operator") operator: Operator? = null,
        @JsonProperty("replyTo") replyTo: ReplyTo? = null,
        @JsonProperty("caller") caller: CallerWire? = null,
        @JsonProperty("actingTenant") actingTenant: String? = null,
        @JsonProperty("target") target: TargetScope? = null,
        @JsonProperty("relayed") relayed: Boolean = false,
        @JsonProperty("assigned") assigned: Boolean = false,
        @JsonProperty("decidedAt") decidedAt: Long? = null,
    ) : this(
        type = type,
        id = id,
        requestId = requestId,
        ref = ref,
        cachedBody = body,
        rawBodyBytes = null,
        rawBodyText = null,
        expectedVersion = expectedVersion,
        scope = scope,
        headers = headers,
        causation = causation,
        operator = operator,
        replyTo = replyTo,
        caller = caller,
        actingTenant = actingTenant,
        target = target,
        relayed = relayed,
        assigned = assigned,
        decidedAt = decidedAt,
    )

    /** The command's body as a JSON tree, materialized lazily when the wire carries raw UTF-8 JSON. */
    val body: JsonNode
        get() = cachedBody ?: materializeBody().also { cachedBody = it }

    internal fun rawBytes(): ByteArray? = rawBodyBytes ?: rawBodyText?.toByteArray(Charsets.UTF_8)

    private fun materializeBody(): JsonNode {
        val raw = rawBodyBytes
        if (raw != null) {
            return ClusterCodec.mapper.readTree(raw)
        }
        return ClusterCodec.mapper.readTree(checkNotNull(rawBodyText))
    }
    override fun equals(other: Any?): Boolean =
        this === other || other is CommandWire && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    // Its command's type alone, not its body, which holds the command's write-only values.
    override fun toString(): String = "CommandWire(" +
        "type=$type, id=$id, requestId=$requestId, ref=$ref, expectedVersion=$expectedVersion, scope=$scope, headers=$headers, causation=$causation, operator=$operator, replyTo=$replyTo, actingTenant=$actingTenant, target=$target, relayed=$relayed, assigned=$assigned, decidedAt=$decidedAt)"

    private fun valueFields(): List<Any?> =
        listOf(type, id, requestId, ref, body, expectedVersion, scope, headers, causation, operator, replyTo, caller, actingTenant, target, relayed, assigned, decidedAt)

    /** This CommandWire with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        type: String = this.type,
        id: String = this.id,
        requestId: String = this.requestId,
        ref: AggregateRef = this.ref,
        body: JsonNode = this.body,
        expectedVersion: Int? = this.expectedVersion,
        scope: Scope = this.scope,
        headers: Map<String, String> = this.headers,
        causation: Causation? = this.causation,
        operator: Operator? = this.operator,
        replyTo: ReplyTo? = this.replyTo,
        caller: CallerWire? = this.caller,
        actingTenant: String? = this.actingTenant,
        target: TargetScope? = this.target,
        relayed: Boolean = this.relayed,
        assigned: Boolean = this.assigned,
        decidedAt: Long? = this.decidedAt,
    ): CommandWire = CommandWire(
        type,
        id,
        requestId,
        ref,
        body,
        expectedVersion,
        scope,
        headers,
        causation,
        operator,
        replyTo,
        caller,
        actingTenant,
        target,
        relayed,
        assigned,
        decidedAt,
    )

    /**
     * The REJECTED result of this command, refused at [hop] with [error] before any decide function ran: the command
     * intake's and a forward's owner's answer to a command they do not run, named by its command's function.
     */
    internal fun refused(hop: Hop, error: ErrorInfo, now: Long): CommandResult = CommandResult(
        commandId = id,
        requestId = requestId,
        correlationId = causation?.correlationId ?: id,
        ref = ref,
        hop = hop,
        function = FunctionInfo(
            FunctionKind.COMMAND,
            ref.type.context,
            ref.type.name,
            type.substringAfterLast('.').ifBlank { type },
        ),
        status = CommandResult.Status.REJECTED,
        error = error,
        signalTime = now,
    )

    @InternalWowApi
    companion object {
        /** A CommandWire of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(
            type: String,
            id: String,
            requestId: String,
            ref: AggregateRef,
            body: JsonNode,
            expectedVersion: Int? = null,
            scope: Scope = Scope.NONE,
            headers: Map<String, String> = emptyMap(),
            causation: Causation? = null,
            operator: Operator? = null,
            replyTo: ReplyTo? = null,
            caller: CallerWire? = null,
            actingTenant: String? = null,
            target: TargetScope? = null,
            relayed: Boolean = false,
            assigned: Boolean = false,
            decidedAt: Long? = null,
        ): CommandWire = CommandWire(
            type,
            id,
            requestId,
            ref,
            body,
            expectedVersion,
            scope,
            headers,
            causation,
            operator,
            replyTo,
            caller,
            actingTenant,
            target,
            relayed,
            assigned,
            decidedAt,
        )
        internal fun fromRawBytes(
            type: String,
            id: String,
            requestId: String,
            ref: AggregateRef,
            rawBodyBytes: ByteArray,
            expectedVersion: Int? = null,
            scope: Scope = Scope.NONE,
            headers: Map<String, String> = emptyMap(),
            causation: Causation? = null,
            operator: Operator? = null,
            replyTo: ReplyTo? = null,
            caller: CallerWire? = null,
            actingTenant: String? = null,
            target: TargetScope? = null,
            relayed: Boolean = false,
            assigned: Boolean = false,
            decidedAt: Long? = null,
        ): CommandWire = CommandWire(
            type = type,
            id = id,
            requestId = requestId,
            ref = ref,
            cachedBody = null,
            rawBodyBytes = rawBodyBytes,
            rawBodyText = null,
            expectedVersion = expectedVersion,
            scope = scope,
            headers = headers,
            causation = causation,
            operator = operator,
            replyTo = replyTo,
            caller = caller,
            actingTenant = actingTenant,
            target = target,
            relayed = relayed,
            assigned = assigned,
            decidedAt = decidedAt,
        )

        internal fun fromRawText(
            type: String,
            id: String,
            requestId: String,
            ref: AggregateRef,
            rawBodyText: String,
            expectedVersion: Int? = null,
            scope: Scope = Scope.NONE,
            headers: Map<String, String> = emptyMap(),
            causation: Causation? = null,
            operator: Operator? = null,
            replyTo: ReplyTo? = null,
            caller: CallerWire? = null,
            actingTenant: String? = null,
            target: TargetScope? = null,
            relayed: Boolean = false,
            assigned: Boolean = false,
            decidedAt: Long? = null,
        ): CommandWire = CommandWire(
            type = type,
            id = id,
            requestId = requestId,
            ref = ref,
            cachedBody = null,
            rawBodyBytes = null,
            rawBodyText = rawBodyText,
            expectedVersion = expectedVersion,
            scope = scope,
            headers = headers,
            causation = causation,
            operator = operator,
            replyTo = replyTo,
            caller = caller,
            actingTenant = actingTenant,
            target = target,
            relayed = relayed,
            assigned = assigned,
            decidedAt = decidedAt,
        )
    }
}

/**
 * Where the receipt of a cross-context command goes when the target rejects it: the receipts
 * topic of [context], the sender's, and the saga handler [subscription] (`processor.function`) whose execution of the
 * commit [ref]@[version] derived it, the [executionId] the saga's `@OnRejected` handler gets. The design's
 * `{context, subscription}` carries the commit too, so the receipt names the execution exactly.
 *
 * [committed] asks for the success receipt too: the saga has an `@OnCommitted` handler of the command, so the target
 * sends the receipt of its commit there as well; defaults to `false` when omitted.
 *
 * A reply that cannot name its execution does not exist (#8133): its fields are those of an [ExecutionId], built once
 * here, so a context holding `.`, `:` or `%`, or a version below 1, is refused where the reply is read (inside a command
 * record's decode, which parks the record by its key, or a forward's, which is refused as malformed), never when a
 * receipt is built after the command was decided.
 */
@InternalWowApi
class ReplyTo(
    val context: String,
    val subscription: String,
    val ref: AggregateRef,
    val version: Int,
    val committed: Boolean = false,
) {
    init {
        require(context.isNotBlank()) { "A reply names its context." }
        require(subscription.isNotBlank()) { "A reply names its subscription." }
    }

    // Its execution's own rules, not restated: a field written nowhere, and read by neither equals nor the JSON.
    private val execution = ExecutionId(context, subscription, ref, version)

    /** The saga's execution that derived the command. */
    fun executionId(): ExecutionId = execution

    override fun equals(other: Any?): Boolean =
        this === other || other is ReplyTo && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String = "ReplyTo(" +
        "context=$context, subscription=$subscription, ref=$ref, version=$version, committed=$committed)"

    private fun valueFields(): List<Any?> = listOf(context, subscription, ref, version, committed)

    /** This ReplyTo with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        context: String = this.context,
        subscription: String = this.subscription,
        ref: AggregateRef = this.ref,
        version: Int = this.version,
        committed: Boolean = this.committed,
    ): ReplyTo = ReplyTo(context, subscription, ref, version, committed)

    @InternalWowApi
    companion object {
        /** A ReplyTo of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(
            context: String,
            subscription: String,
            ref: AggregateRef,
            version: Int,
            committed: Boolean = false
        ): ReplyTo = ReplyTo(context, subscription, ref, version, committed)

        /** The reply to [execution], a saga's of [context], asking for the success receipt too when [committed]. */
        fun of(context: String, execution: ExecutionId, committed: Boolean = false): ReplyTo =
            ReplyTo(context, execution.subscription, execution.ref, execution.version, committed)
    }
}

/**
 * The cluster channel's one message kind for now: a node forwards [command] to the owner of its
 * partition and waits for the reply until [deadline] (epoch milliseconds). [transport] carries the command's wait
 * context and the trace context it executes in, in the one form of a transport ([TransportCodec]);
 * null when it has neither. The wait's origin stays the node the command arrived at, so later hops
 * signal that node directly, never through the channel.
 *
 * Every cluster message carries its [format], which its reader compares ([ClusterCodec]): a node refuses a forward of
 * a format it does not read ([Refusal.UNKNOWN_FORMAT]), so its sender knows it did not run it. A reader ignores the
 * fields it does not know, so a node reads what a node of the next minor version adds within the format.
 */
@InternalWowApi
data class ForwardCommand(
    val format: Int = FORMAT,
    val command: CommandWire,
    val transport: Transport? = null,
    val deadline: Long,
) {
    @InternalWowApi
    companion object {
        /** The format of this structure. */
        const val FORMAT: Int = 1
    }
}

/**
 * The owner's reply to a [ForwardCommand]: the [result] its execution reached at COMMITTED (a commit, a duplicate,
 * no change, a rejection or a failure), followed by the later hops it [reached] at once (the next
 * HANDLED hop of a command that changed nothing, or of a duplicate whose subscription is past it).
 * Hops reached later are signalled to the wait's origin.
 *
 * A node that does not take the command answers [refused] instead, with one of the [Refusal] codes; the sender then
 * executes the command itself. A reply of a format the sender does not read, or with a result of one, leaves the
 * forward's outcome unknown to it ([ClusterCodec.decodeReply]): the owner may have run the command.
 */
@InternalWowApi
data class ForwardReply(
    val format: Int = FORMAT,
    val result: CommandResult? = null,
    val reached: List<CommandResult> = emptyList(),
    val refused: String? = null,
) {
    init {
        require((result == null) != (refused == null)) { "A forward reply has either a result or a refusal." }
    }

    @InternalWowApi
    companion object {
        /** The format of this structure. */
        const val FORMAT: Int = 1

        fun refused(code: String): ForwardReply = ForwardReply(refused = code)
    }
}

/**
 * Why a node refused a forwarded command.
 *
 * A refusal always means **not run**: the sender may execute the command locally before its deadline, even for a
 * refusal code a newer minor adds that this node does not name here.
 */
@InternalWowApi
object Refusal {
    /** The node neither owns the command's partition nor is about to. */
    const val NOT_OWNER = "not-owner"

    /** The forward's deadline passed before the node took it. */
    const val EXPIRED = "expired"

    /** The node does not know the command's aggregate or command type, such as a node of an older version. */
    const val UNKNOWN_TYPE = "unknown-type"

    /**
     * The forward is larger than the node's internal port takes (`spring.http.codecs.max-in-memory-size`): the
     * node did not read it, so the sender runs the command itself.
     */
    const val TOO_LARGE = "too-large"

    /**
     * The forward, or its command's result format, is of a format the node does not read ([ClusterCodec]), such as a
     * node of a later version's: the node did not run it, so the sender runs the command itself.
     */
    const val UNKNOWN_FORMAT = "unknown-format"

    /** The node could not read the forward at all, a body that is not a forward: it did not run it. */
    const val MALFORMED = "malformed"
}

/**
 * The live nodes of [service], as one of its nodes knows them (`GET /wow/internal/members`): each node's id and
 * internal address (`host:port`), so a node of another service resolves a wait's [me.ahoo.wow.spi.wait.Origin] by
 * node id without carrying internal addresses on stored rows or published records (#7856).
 */
@InternalWowApi
data class ClusterMembers(
    val format: Int = FORMAT,
    val service: String,
    val members: List<NodeEndpoint>,
) {
    /** One live node of [service]: its [node] id and internal [address] (`host:port`). */
    @InternalWowApi
    data class NodeEndpoint(val node: String, val address: String)

    @InternalWowApi
    companion object {
        /** The format of this structure. */
        const val FORMAT: Int = 1
    }
}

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
 * result is read as `UNKNOWN` ([WowJson.readerBuilder]), so a node of the minor version before reads a newer one's.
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
    internal val mapper: JsonMapper = WowJson.readerBuilder()
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .build()

    private val forwardCodec = ForwardCodec(mapper)
    private val replyWriter = mapper.writerFor(ForwardReply::class.java)
    private val replyReader = mapper.readerFor(ForwardReply::class.java)
    private val membersWriter = mapper.writerFor(ClusterMembers::class.java)
    private val membersReader = mapper.readerFor(ClusterMembers::class.java)
    private val parkedWriter = mapper.writerFor(ParkedNotification::class.java)
    private val parkedReader = mapper.readerFor(ParkedNotification::class.java)
    private val signalWriter = mapper.writerFor(WaitSignal::class.java)
    private val signalReader = mapper.readerFor(WaitSignal::class.java)

    fun encode(message: ForwardCommand): ByteArray = forwardCodec.encode(message)

    fun encode(message: ForwardReply): ByteArray = replyWriter.writeValueAsBytes(message)

    /** The forward [bytes] hold; an [UnknownFormatException] when it is of another format. */
    fun decodeCommand(bytes: ByteArray): ForwardCommand = forwardCodec.decode(bytes).also {
        readable("A forward", it.format, ForwardCommand.FORMAT)
    }

    /** The reply [bytes] hold; an [UnknownFormatException] when it, or one of its results, is of another format. */
    fun decodeReply(bytes: ByteArray): ForwardReply = replyReader.readValue<ForwardReply>(bytes).also { reply ->
        readable("A forward's reply", reply.format, ForwardReply.FORMAT)
        reply.result?.let { readable(it) }
        reply.reached.forEach { readable(it) }
    }

    fun encode(members: ClusterMembers): ByteArray = membersWriter.writeValueAsBytes(members)

    /** The cluster members [bytes] hold; an [UnknownFormatException] when it is of another format. */
    fun decodeMembers(bytes: ByteArray): ClusterMembers =
        membersReader.readValue<ClusterMembers>(bytes).also {
            readable("A cluster member list", it.format, ClusterMembers.FORMAT)
        }

    fun encode(notification: ParkedNotification): ByteArray = parkedWriter.writeValueAsBytes(notification)

    /** The parked notification [bytes] hold; an [UnknownFormatException] when it is of another format. */
    fun decodeParked(bytes: ByteArray): ParkedNotification =
        parkedReader.readValue<ParkedNotification>(bytes).also {
            readable("A parked notification", it.format, ParkedNotification.FORMAT)
        }

    fun encode(signal: WaitSignal): ByteArray = signalWriter.writeValueAsBytes(signal)

    /** The signal [bytes] hold; an [UnknownFormatException] when it, or its result, is of another format. */
    fun decodeSignal(bytes: ByteArray): WaitSignal = readable(signalReader.readValue<WaitSignal>(bytes))

    /**
     * A batch of signals to one node, a JSON array of what [encode] writes for each, which every node of this version
     * reads. A batch a node refuses as malformed is sent again one signal a request, once, so that a signal it cannot
     * read costs only itself (`HttpSignalSender`).
     */
    fun encodeSignals(signals: List<WaitSignal>): ByteArray = mapper.writeValueAsBytes(signals)

    /**
     * The signals of a request body: one signal ([encode]) or a batch ([encodeSignals]); an [UnknownFormatException]
     * when one of them, or its result, is of another format.
     */
    fun decodeSignals(bytes: ByteArray): List<WaitSignal> {
        val tree = mapper.readTree(bytes)
        return if (tree.isArray) {
            tree.asSequence().map { readable(mapper.treeToValue(it, WaitSignal::class.java)) }.toList()
        } else {
            listOf(readable(mapper.treeToValue(tree, WaitSignal::class.java)))
        }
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
    fun wire(model: AggregateModel<*>, command: Command<*>): CommandWire =
        wire(model.commandType(command.body.javaClass).name, command)

    /**
     * [command], a command of [model], in its wire form for inter-node forwarding: serializes the body directly to JSON
     * text with [CommandBodyJson.text] without constructing an intermediate `JsonNode` DOM tree.
     */
    internal fun wireForForward(model: AggregateModel<*>, command: Command<*>): CommandWire =
        CommandWire.fromRawText(
            type = model.commandType(command.body.javaClass).name,
            id = command.id,
            requestId = command.requestId,
            ref = command.ref,
            rawBodyText = CommandBodyJson.text(command.body),
            expectedVersion = command.expectedVersion,
            scope = command.scope,
            headers = command.headers,
            causation = command.causation,
            operator = command.operator,
            caller = command.caller?.let(CallerWire::of),
            assigned = command.assigned,
            decidedAt = command.decidedAt,
        )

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
        )

    /** How a command's body is read: as admission reads a port's ([CommandBodies]), but for an unknown `null`. */
    private val bodies = CommandBodies(mapper, unknownNullIsAbsent = true)

    /**
     * The command [wire] holds, its body read as [model]'s command type of that name by the rule admission reads a
     * port's body with ([CommandBodies.decode]): a property the type does not have, or a value it cannot take, refuses
     * it ([WireCommand.Malformed], with the error a port refuses it with). A body that reaches the context from
     * outside it, on its command topic or in a forward from another node, is input, and the owner of the command type
     * refuses what it does not declare, as on its ports (#7303). A property the type does not have that holds `null` is
     * absent, at any depth but within an object whose class has a `@JsonUnwrapped` property and is read through its
     * constructor, where Jackson refuses it ([CommandBodies]) (#7534): the body was written by a node from an object
     * whose class has the property, or read by a port with such a class, and the `null` gives nothing this node's class
     * could keep; a port, where it can be a client's misspelt "clear it", refuses it. [WireCommand.UnknownType] when the
     * model has no command type of that name. One read of the tree: the reader differs from [mapper]'s in refusing an
     * unknown property, but for one that holds `null`.
     */
    fun command(model: AggregateModel<*>, wire: CommandWire): WireCommand =
        model.findCommandType(wire.type)?.let { command(it, wire) } ?: WireCommand.UnknownType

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
     * fields: the command's own (a blank id or request id, a negative expected version) or its caller's (#8089). The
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

    private fun commandOf(wire: CommandWire, body: Any): Command<*> =
        Command(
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
        )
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
