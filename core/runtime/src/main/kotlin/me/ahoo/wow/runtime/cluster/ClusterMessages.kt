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
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.schedule.ScheduleContext
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.spi.id.DerivedIds
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.log.TransportCodec
import tools.jackson.databind.JsonNode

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
 * without the mark, or a marked one that carries no caller, is not authorized there. A marked one whose caller is a
 * service acting as itself, which no relaying node writes, is refused as `wow.command.malformed`.
 * The service's own records, a topic-routed command, a saga's and the ledger's, are not marked (defaulting to `false`
 * when omitted by an external topic producer), whatever caller they carry.
 *
 * [assigned] is [Command.assigned]: admission chose the id of a creation that named none. A producer that sets it is
 * answered, for a request committed on another aggregate, with that commit, after the reach check, as by naming that
 * aggregate. Optional fields default to `null` or `false` when omitted by a caller or external producer; a `null` for
 * [assigned] or [relayed] makes the record undecodable.
 *
 * [sourceAppendId] is [Command.sourceAppendId], the commit that set the schedule a timer sends the command for, absent
 * on any other. It is dropped from a record that is not as a timer writes it ([admittedSource]): one that carries a
 * [caller] or a [replyTo], is [relayed], has an [id] that is not its [requestId], a [requestId] the framework does not
 * give, or no schedule in its [headers]. A blank one makes the command malformed, whoever sent it.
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
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val sourceAppendId: String?,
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
        @JsonProperty("sourceAppendId") sourceAppendId: String? = null,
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
        sourceAppendId = sourceAppendId,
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
        "type=$type, id=$id, requestId=$requestId, ref=$ref, expectedVersion=$expectedVersion, scope=$scope, headers=$headers, causation=$causation, operator=$operator, " +
        "replyTo=$replyTo, actingTenant=$actingTenant, target=$target, relayed=$relayed, assigned=$assigned, decidedAt=$decidedAt, sourceAppendId=$sourceAppendId)"

    private fun valueFields(): List<Any?> =
        listOf(type, id, requestId, ref, body, expectedVersion, scope, headers, causation, operator, replyTo, caller, actingTenant, target, relayed, assigned, decidedAt, sourceAppendId)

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
        sourceAppendId: String? = this.sourceAppendId,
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
        sourceAppendId,
    )

    /**
     * The REJECTED result of this command, refused with [error] before the kernel looked its request id up, so at its
     * context's ACCEPTED, as admission refuses (#10749): the command intake's and a forward's owner's answer to a
     * command they do not run, named by its command's function.
     */
    internal fun refused(error: ErrorInfo, now: Long): CommandResult = CommandResult(
        commandId = id,
        requestId = requestId,
        correlationId = causation?.correlationId ?: id,
        ref = ref,
        hop = Hop.accepted(ref.type.context),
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
            sourceAppendId: String? = null,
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
            sourceAppendId,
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
            sourceAppendId: String? = null,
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
            sourceAppendId = sourceAppendId,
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
            sourceAppendId: String? = null,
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
            sourceAppendId = sourceAppendId,
        )
    }
}

/**
 * The source commit this record's command is admitted with ([Command.sourceAppendId]), the one rule of the command topic
 * and of a forward: only a timer sends one, so a record that is not as a timer writes it
 * ([me.ahoo.wow.runtime.timer.ContextTimerFirer]) loses it, and is admitted as any other of its kind. A timer's has no
 * caller and none relayed it, awaits no receipt, is sent under a request id only the framework gives, which is its
 * command's id too, and says in its headers which time of its schedule it is sent for. So no caller and no producer of
 * plain commands chooses what its command is compared with. A record that names no source is asked nothing else.
 */
internal fun CommandWire.admittedSource(): String? = sourceAppendId?.takeIf {
    caller == null && !relayed && replyTo == null && id == requestId &&
        DerivedIds.isFrameworkRequestId(requestId) && ScheduleContext.of(headers) != null
}

/**
 * Where the receipt of a cross-context command goes when the target rejects it: the receipts
 * topic of [context], the sender's, and the saga handler [subscription] (`processor.function`) whose execution of the
 * commit [ref]@[version] derived it, the [executionId] the saga's `@OnRejected` handler gets. The design's
 * `{context, subscription}` carries the commit too, so the receipt names the execution exactly.
 *
 * [partition] is the one of the receipts topic the receipt goes to, which the target writes it to as it is: the partition
 * the sender's own log gives [ref], so a saga aggregate's receipts keep their order, and their place when the receipts
 * topic gains partitions. Only the sender knows its log's partition count, so the reply names it; one that does not, or
 * names a negative one, is refused where the reply is read, as below, never taken for partition 0.
 *
 * [committed] asks for the success receipt too: the saga has an `@OnCommitted` handler of the command, or a parked
 * retry of a log saga awaits the commit of its parked version to settle its ledger state, so the target sends the
 * receipt of its commit there as well; defaults to `false` when omitted.
 *
 * A reply that cannot name its execution does not exist (#8133): its fields are those of an [ExecutionId], built once
 * here, so a context holding `.`, `:` or `%`, or a version below 1, is refused where the reply is read (inside a command
 * record's decode, which parks the record by its key, or a forward's, which is refused as malformed), never when a
 * receipt is built after the command was decided.
 */
@InternalWowApi
@Poko
class ReplyTo(
    val context: String,
    val subscription: String,
    val ref: AggregateRef,
    val version: Int,
    val partition: Int,
    val committed: Boolean = false,
) {
    init {
        require(context.isNotBlank()) { "A reply names its context." }
        require(subscription.isNotBlank()) { "A reply names its subscription." }
        require(partition >= 0) { "A reply's partition is never negative: $partition." }
    }

    // Its execution's own rules, not restated: a field written nowhere, and read by neither equals nor the JSON.
    private val execution = ExecutionId(context, subscription, ref, version)

    /** The saga's execution that derived the command. */
    fun executionId(): ExecutionId = execution

    /** This ReplyTo with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        context: String = this.context,
        subscription: String = this.subscription,
        ref: AggregateRef = this.ref,
        version: Int = this.version,
        partition: Int = this.partition,
        committed: Boolean = this.committed,
    ): ReplyTo = ReplyTo(context, subscription, ref, version, partition, committed)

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
            partition: Int,
            committed: Boolean = false
        ): ReplyTo = ReplyTo(context, subscription, ref, version, partition, committed)

        /**
         * The reply to [execution], a saga's of [context], in [partition] of its receipts topic, asking for the success
         * receipt too when [committed].
         */
        fun of(context: String, execution: ExecutionId, partition: Int, committed: Boolean = false): ReplyTo =
            ReplyTo(context, execution.subscription, execution.ref, execution.version, partition, committed)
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
 * no change, a rejection or a failure), or at ACCEPTED when the owner could not read the body, followed by the later
 * hops it [reached] at once (the next HANDLED hop of a command that changed nothing, or of a duplicate whose
 * subscription is past it).
 * Hops reached later are signalled to the wait's origin.
 *
 * A node that does not take the command answers [refused] instead, with one of the [Refusal] codes; the sender then
 * executes the command itself. A command whose request the log holds under another source commit is answered with a
 * [sourceConflict]: it was not run and no node may run it, so it is no refusal, and the sender fails it as its own kernel
 * would ([me.ahoo.wow.kernel.SourceCommitConflictException]). Exactly one of the three is set. A reply of a format the sender does not read, or with a result of one, leaves the
 * forward's outcome unknown to it ([ClusterCodec.decodeReply]): the owner may have run the command.
 */
@InternalWowApi
data class ForwardReply(
    val format: Int = FORMAT,
    val result: CommandResult? = null,
    val reached: List<CommandResult> = emptyList(),
    val refused: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val sourceConflict: SourceConflict? = null,
) {
    init {
        require(listOfNotNull(result, refused, sourceConflict).size == 1) {
            "A forward reply has exactly one of a result, a refusal and a source conflict."
        }
    }

    @InternalWowApi
    companion object {
        /** The format of this structure. */
        const val FORMAT: Int = 1

        fun refused(code: String): ForwardReply = ForwardReply(refused = code)
    }
}

/**
 * What the owner of a forwarded command found under its request id: a commit or a void of [storedSourceAppendId], null
 * when it records none. The sender knows the source it sent, so the reply does not repeat it.
 */
@InternalWowApi
data class SourceConflict(
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val storedSourceAppendId: String?,
) {
    init {
        require(storedSourceAppendId == null || storedSourceAppendId.isNotBlank()) {
            "A source conflict's storedSourceAppendId is never blank."
        }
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
