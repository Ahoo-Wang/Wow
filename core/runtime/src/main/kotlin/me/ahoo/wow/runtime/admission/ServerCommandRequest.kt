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

package me.ahoo.wow.runtime.admission

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.spi.wait.WaitContext
import tools.jackson.databind.JsonNode

/**
 * The server side of a `CommandRequest`: what the gateway receives from any client, the HTTP edge or the in-process
 * client, before admission. A command a context's command topic delivers is admitted by the intake instead
 * ([ServiceCommandAdmission]). What the route fixed ([context], [aggregate],
 * [command] and, on an instance route, [aggregateId]), the undecoded [body], who sent it ([caller]), and the facts the
 * request's headers gave: a cross-scope [targetScope] (`Wow-Scope`), a [requestId] (`Wow-Request-Id`), an
 * [expectedVersion] (`If-Match`), the request facts in [headers], and the [wait] plan (`Wow-Wait`; the default plan
 * when absent).
 *
 * [command] is the command type's model name (or a former name, `@Alias`), or the part of it after the aggregate type
 * (`AddItem` for `shop.cart.AddItem`). A request built from a command object ([of] with a [CommandBody.Value] and an
 * [AggregateRef]) names its command by the object's class name, and admission derives the command type
 * from the class: from the models of the node for a context it serves, from the contract of a peer context.
 * Identity is not taken from anywhere else: not from [headers] (a header named `Wow-…` or `wow.…` is reserved and
 * refused) and never from the body. [tenantId] is the tenant the request's ref names: admission decides the
 * tenant as always (the caller's, a cross-scope target's or the one fixed for the type) and refuses a request whose
 * ref names another.
 *
 * [trace] holds the trace context the request arrived with, such as the W3C `traceparent` and
 * `tracestate` headers: delivery metadata, never a fact, which only an observer reads.
 *
 * [call] is the root command a service identity's synchronous call acts for (the `Wow-Call` header):
 * admission takes it only from a caller that is a [service][Caller.service] identity.
 *
 * [frameworkRequestId] says that [requestId] is one the framework derived while deciding a command, for a call the
 * decide function sends: admission takes its prefix (`wow:`), which it refuses from any other request but the
 * service's own call ([CallContext.isOwn], #7064, #7692). The in-process client sets it, and the internal port for a
 * caller's request whose root marks its id so ([CallRequest.frameworkRequestId]).
 *
 * Fields may be added: construct a request with [of], naming the facts it has; the constructor is internal to Wow.
 */
@Poko
class ServerCommandRequest @InternalWowApi constructor(
    val context: String,
    val aggregate: String,
    val command: String,
    val body: CommandBody,
    val caller: Caller = Caller.ANONYMOUS,
    val aggregateId: String? = null,
    val targetScope: TargetScope? = null,
    val requestId: String? = null,
    val expectedVersion: Int? = null,
    val headers: Map<String, String> = emptyMap(),
    val wait: WaitPlan? = null,
    val trace: Map<String, String> = emptyMap(),
    val call: CallContext? = null,
    val tenantId: String? = null,
    @property:InternalWowApi
    val frameworkRequestId: Boolean = false,
) {
    init {
        require(context.isNotBlank()) { "A command request names its context." }
        require(aggregate.isNotBlank()) { "A command request names its aggregate." }
        require(command.isNotBlank()) { "A command request names its command." }
    }

    /** This ServerCommandRequest with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        context: String = this.context,
        aggregate: String = this.aggregate,
        command: String = this.command,
        body: CommandBody = this.body,
        caller: Caller = this.caller,
        aggregateId: String? = this.aggregateId,
        targetScope: TargetScope? = this.targetScope,
        requestId: String? = this.requestId,
        expectedVersion: Int? = this.expectedVersion,
        headers: Map<String, String> = this.headers,
        wait: WaitPlan? = this.wait,
        trace: Map<String, String> = this.trace,
        call: CallContext? = this.call,
        tenantId: String? = this.tenantId,
        frameworkRequestId: Boolean = this.frameworkRequestId,
    ): ServerCommandRequest = ServerCommandRequest(
        context,
        aggregate,
        command,
        body,
        caller,
        aggregateId,
        targetScope,
        requestId,
        expectedVersion,
        headers,
        wait,
        trace,
        call,
        tenantId,
        frameworkRequestId,
    )

    // Its body as a CommandBody names it, never a value: it holds the write-only values the caller sent.

    companion object {
        /**
         * A request for [command] of [aggregate] in [context] with [body], and any of the request's other facts, each
         * named: who sends it ([caller], anonymous by default), the aggregate it targets ([aggregateId]; none for a
         * command that creates one with an id it is given), the tenant its ref names ([tenantId], which must be the one
         * admission decides; none to take that one), the scope a cross-scope caller acts in ([targetScope],
         * `Wow-Scope`), the request id that makes it idempotent ([requestId], `Wow-Request-Id`; a new one by default),
         * the version the caller believes the aggregate is at ([expectedVersion], `If-Match`), the request facts
         * admission may keep on the command ([headers]), what the caller waits for ([wait], `Wow-Wait`; the default
         * plan when none) and the trace context it arrived with ([trace]).
         */
        @JvmStatic
        @JvmOverloads
        fun of(
            context: String,
            aggregate: String,
            command: String,
            body: CommandBody,
            caller: Caller = Caller.ANONYMOUS,
            aggregateId: String? = null,
            tenantId: String? = null,
            targetScope: TargetScope? = null,
            requestId: String? = null,
            expectedVersion: Int? = null,
            headers: Map<String, String> = emptyMap(),
            wait: WaitPlan? = null,
            trace: Map<String, String> = emptyMap(),
        ): ServerCommandRequest = ServerCommandRequest(
            context, aggregate, command, body, caller, aggregateId, targetScope, requestId, expectedVersion, headers, wait,
            trace, tenantId = tenantId,
        )

        /**
         * A request for the command object [command] to the aggregate [ref] names, with the other facts [of] names:
         * its context and aggregate are [ref]'s type, its command type the one admission derives from [command]'s
         * class, its tenant [ref]'s and its aggregate id [ref]'s, none for an [unassigned][AggregateRef.isAssigned]
         * ref (a creation that leaves its id to admission). The object is not encoded: admission checks it as it is,
         * and the command carries it, so it is not changed once sent.
         */
        @JvmStatic
        @JvmOverloads
        fun of(
            command: Any,
            ref: AggregateRef,
            caller: Caller = Caller.ANONYMOUS,
            aggregateId: String? = ref.id.takeIf { ref.isAssigned },
            tenantId: String? = ref.tenantId,
            targetScope: TargetScope? = null,
            requestId: String? = null,
            expectedVersion: Int? = null,
            headers: Map<String, String> = emptyMap(),
            wait: WaitPlan? = null,
            trace: Map<String, String> = emptyMap(),
        ): ServerCommandRequest = of(
            ref.type.context, ref.type.name, command.javaClass.name, CommandBody.Value(command), caller, aggregateId,
            tenantId, targetScope, requestId, expectedVersion, headers, wait, trace,
        )
    }
}

/**
 * The body of a [ServerCommandRequest]: JSON [Bytes] as received, a JSON [Tree] already parsed, or the command object itself
 * ([Value]).
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
sealed interface CommandBody {
    /** A JSON document as received; decoding it is admission's job, so a malformed one is answered as such. */
    class Bytes(val bytes: ByteArray) : CommandBody {
        override fun toString(): String = "Bytes(${bytes.size})"
    }

    /** A parsed JSON document. */
    @Poko
    class Tree @InternalWowApi constructor(val node: JsonNode) : CommandBody {
        // Its size alone: the document holds the write-only values the caller sent.
        override fun toString(): String = "Tree(size=${node.size()})"

        companion object {
            /** A Tree of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            fun of(node: JsonNode): Tree = Tree(node)
        }
    }

    /**
     * The command object itself: admission takes it as it is, without decoding it, and checks it as it
     * checks a decoded body; it must be of the command type the request names.
     */
    @Poko
    class Value @InternalWowApi constructor(val command: Any) : CommandBody {
        // The command named by its class alone: it holds the command's write-only values.
        override fun toString(): String = "Value(command=${command.javaClass.name})"

        companion object {
            /** A Value of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            fun of(command: Any): Value = Value(command)
        }
    }

    companion object {
        /** [json] as a body. */
        @JvmStatic
        fun of(json: String): CommandBody = Bytes(json.toByteArray())
    }
}

/**
 * The root command a synchronous call acts for, as the calling service asserts it: the call's command
 * id [commandId] (the id its saga derived, so a wait that follows the saga finds it), and the root command's tenant
 * [tenantId], [scope], [operator] and the [causation] that makes it a derived command,
 * with the [wait] context a wait that follows the saga goes on with, and the root request's [facts] that
 * propagate ([RequestFacts.PROPAGATED]), such as the calling application: only those, whatever the
 * map it is built with holds, so a call never carries the client's address or `User-Agent`.
 *
 * Admission trusts it only from a [service][Caller.service] identity, and then acts as for a command another context
 * sent through its command topic: the command is in [tenantId] and [scope], an aggregate it creates belongs to them, an
 * existing one is not checked against them, its propagating facts are [facts] (not the calling service's own), and its
 * result is the one at COMMITTED.
 *
 * A call made for a caller's [request] (a service's `wow-client` in service mode) names no [causation], as a request
 * at a public port names none, and has [tenantId], [scope] and [operator] of the caller's own. Admission decides it as
 * that caller's request, the caller as [callerOf] reads it, in the target the request names: where it may land
 * (#7509), and, since it records that caller and no causation, the kernel's owner and space guard, the access policies
 * and the authorizer, told that a calling service vouches for the caller (#7692), and the public port's refusals
 * ([isOwn]). A call has a causation or a request, never both and never neither.
 *
 * Fields may be added: construct it with [of]; the constructor is internal to Wow.
 */
class CallContext @InternalWowApi constructor(
    val commandId: String,
    val tenantId: String,
    val scope: Scope,
    val causation: Causation?,
    val operator: Operator? = null,
    @property:WowSpi
    val wait: WaitContext? = null,
    facts: Map<String, String> = emptyMap(),
    /**
     * The tenant the calling saga's execution acts for, which the target decides the tenant of its type from: a
     * [tenantId] that is it names none. Null when the caller does not say, [tenantId] then counting as named.
     */
    val actingTenant: String? = null,
    /**
     * The request of a caller this call is made for, whose own tenant, scope and operator [tenantId], [scope] and
     * [operator] are; null for a saga's call, the service's own.
     */
    @property:InternalWowApi
    val request: CallRequest? = null,
    /**
     * The append id of the commit whose handling made the service's own call
     * ([me.ahoo.wow.api.decide.Command.sourceAppendId]), null when the caller names none: admission takes it for a
     * call under a request id only the framework gives ([admittedSource]).
     */
    @property:InternalWowApi
    val sourceAppendId: String? = null,
) {
    /** The root request's facts that propagate ([RequestFacts.PROPAGATED]), such as `app_id`. */
    val facts: Map<String, String> = RequestFacts.propagatedOf(facts)

    /**
     * Whether this call is the service's own (#7692): a saga's, or the calling service's as itself, naming its
     * [causation] and no [request]. Only such a call is exempt from the public port's refusals: a caller's [request]
     * made through a call meets them as at the public port, as a request with no call does.
     */
    @InternalWowApi
    val isOwn: Boolean get() = request == null

    /**
     * The caller this call's root is, as [service], the identity of the calling service, asserts it: of [tenantId] and
     * [scope], its subject [operator]'s id, its application the `app_id` of [facts], acting across scopes and reaching its
     * whole tenant ([Caller.tenantLevel]) as [request] says; a [service][Caller.service] identity only when its subject
     * is [service]'s own, since a service asserts no other service as a root (#7509). A subject the framework reserves
     * that is not [service]'s is then an ordinary caller's, which admission refuses ([Caller.reservedSubjectRefusal]).
     * A call carries no roles, so the caller's are not known ([Caller.rolesKnown]): an access policy that asks for one
     * decides neither way.
     */
    @InternalWowApi
    fun callerOf(service: Caller): Caller {
        val subject = operator?.id
        return Caller.of(
            tenantId = tenantId,
            scope = scope,
            subject = subject,
            crossScope = request?.crossScope == true,
            attributes = facts[RequestFacts.APP_ID]?.let { mapOf(Caller.APP to listOf(it)) }.orEmpty(),
            service = subject != null && subject == service.subject,
            tenantLevel = request?.tenantLevel == true,
            rolesKnown = false,
        )
    }

    /** This call without its [wait], every other member kept: a wait of another origin, which the target drops. */
    @InternalWowApi
    fun withoutWait(): CallContext =
        CallContext(commandId, tenantId, scope, causation, operator, null, facts, actingTenant, request, sourceAppendId)

    init {
        require(commandId.isNotBlank()) { "A call names its command id." }
        require(tenantId.isNotBlank()) { "A call names its tenant." }
        require(sourceAppendId == null || sourceAppendId.isNotBlank()) { "A call's sourceAppendId is never blank." }
        // The service's own call names its causation; a caller's request names none, as one at a public port (#7692).
        require((request == null) == (causation != null)) {
            "A call's root is the service's own, naming its causation, or a caller's request, naming none: this one " +
                "names ${if (request == null) "neither" else "both"}."
        }
        // A reach across scopes is an authenticated caller's: one with no subject has none to claim (#7509).
        require(request?.crossScope != true || operator != null) {
            "A call's root that names no operator, an anonymous caller, may not act across scopes."
        }
        // An owner rules a reach over the tenant out: refused here, as the header is parsed. A root with no operator may
        // state it: a command the server derived records its caller with no subject (Command.recordedCaller, #10304).
        require(request?.tenantLevel != true || scope.ownerId == null) {
            "A call's root that names an owner is not tenant-level."
        }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is CallContext && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "CallContext(commandId=$commandId, tenantId=$tenantId, scope=$scope, causation=$causation, " +
            "operator=$operator, wait=$wait, facts=$facts, actingTenant=$actingTenant, request=$request, " +
            "sourceAppendId=$sourceAppendId)"

    private fun valueFields(): List<Any?> =
        listOf(commandId, tenantId, scope, causation, operator, wait, facts, actingTenant, request, sourceAppendId)

    companion object {
        /**
         * The call [commandId] acting for a root command in [tenantId] and [scope], derived by [causation], with the
         * root command's [operator] and the root request's [facts] that propagate.
         */
        @JvmStatic
        @JvmOverloads
        fun of(
            commandId: String,
            tenantId: String,
            scope: Scope,
            causation: Causation,
            operator: Operator? = null,
            facts: Map<String, String> = emptyMap(),
        ): CallContext = CallContext(commandId, tenantId, scope, causation, operator, null, facts)

        /**
         * The call [commandId] acting for a root command in [tenantId] and [scope], derived by [causation], with the
         * root command's [operator], the [wait] context a wait that follows the calling saga goes on with, and the
         * root request's [facts] that propagate.
         */
        @WowSpi
        @JvmStatic
        fun of(
            commandId: String,
            tenantId: String,
            scope: Scope,
            causation: Causation,
            operator: Operator? = null,
            wait: WaitContext?,
            facts: Map<String, String> = emptyMap(),
        ): CallContext = CallContext(commandId, tenantId, scope, causation, operator, wait, facts)
    }
}

/**
 * The request of a caller a service's call is made for ([CallContext.request]): whether the caller may act across
 * scopes ([crossScope]), as the calling service authenticated it, and the [target] scope the request named, null for
 * none. Whether the caller may name it is the target's to decide: it alone knows the targets it reserves.
 * [frameworkRequestId] says that the call's request id is one the framework derived for a call a decide function sent
 * without one ([ServerCommandRequest.frameworkRequestId]). [tenantLevel] says that the caller reaches its whole tenant
 * ([Caller.tenantLevel]), as its resolver stated it to the calling service.
 */
@InternalWowApi
@Poko
class CallRequest(
    val crossScope: Boolean = false,
    val target: TargetScope? = null,
    val frameworkRequestId: Boolean = false,
    val tenantLevel: Boolean = false,
)
