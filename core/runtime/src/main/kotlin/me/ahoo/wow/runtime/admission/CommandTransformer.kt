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

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.ReservationTenancy
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.reservation.KeyReservations
import me.ahoo.wow.spi.reservation.ReservationScope

/**
 * Turns the commands of one [input] type into the command that runs: one command into one command,
 * at admission, after the input is decoded and authorized and before the result is validated. A transformer may
 * change the command's type, the aggregate it is sent to, its body and its headers; it cannot change the request id
 * (retries stay idempotent), the scope or the wait plan, and names no tenant: [CommandTarget] has no field for them.
 * The gateway decides the result's tenant again for its own type. A command that must become several is a saga's work.
 *
 * What it serves:
 *
 * - a command whose request names no aggregate, which the transformer finds, such as changing a password by user name
 *   ([ReservationTargetResolver]);
 * - a mounted command (`@MountedCommand`), which no aggregate decides, such as an import that becomes a creation
 *   command or an external callback in a provider's shape.
 *
 * At most one transformer takes an input type, and every mounted command needs exactly one: the gateway refuses to be
 * built otherwise. The gateway admits the result as a request of its type: its tenant is decided for that type, and a
 * caller of another tenant may not land it in the platform's tenant, `(platform)`, which only callers of that tenant
 * and the service's own code write (#7745). It authorizes the result again when the type or the aggregate changed,
 * and refuses it as `wow.aggregate.not-found` when it names no aggregate and does not create one. The command's result
 * ([me.ahoo.wow.api.result.CommandResult.transformedFrom]) and its event stream's headers ([TRANSFORMED_FROM],
 * [TRANSFORMED_FROM_ID]) record the input.
 *
 * It runs again for every attempt of a request, and what it reads may have changed since: the first attempt may itself
 * have changed it. A request that committed is answered by its commit all the same, whatever the transformer makes of it
 * by now: another aggregate, another command, none or a rejection (#10876, [TransformedRetries]). Two requests of one
 * input type under one request id that name the same aggregate, or none, are so one request, as two requests to one
 * aggregate are. It is not seen, and the request may then commit twice:
 * - on a log whose request key is a partition's, as MongoDB's, while the first attempt has not committed yet and the
 *   transformer finds the retry an aggregate of another partition; on PostgreSQL the key meets both, and one commits;
 * - on every log, when the transformer sends the retry to an aggregate of another type than the first attempt.
 *
 * A transformer refuses its input as a decide function does, by throwing a [me.ahoo.wow.api.decide.RejectedException]
 * (`reject(code, message)` in Kotlin): the command is rejected at `ACCEPTED` with that code, a local name qualified
 * with the input's aggregate (`context.aggregate.code`), with its message and extensions, and so answered with the
 * code's status (422 by default). Nothing is appended, so the events a rejection carries are dropped. Because a
 * transformer may retarget across aggregates or command types, probing the input lane cannot rule out an in-flight or
 * committed attempt elsewhere: on a service's own `context.call`, both a transformer's
 * [me.ahoo.wow.api.decide.RejectedException] and a post-transform validation refusal stay at `ACCEPTED` (treated as
 * `wow.command.unknown`, retrying and parking rather than running `@OnRejected`); place deterministic business
 * rejections in a decide function when `@OnRejected` must react to them. Anything else a transformer throws fails the
 * request.
 */
interface CommandTransformer {
    /** The command type this transformer takes. */
    val input: CommandType

    /** The command [input] becomes. */
    suspend fun transform(input: CommandInput): CommandTarget

    companion object {
        /** The event stream header that names the full type name of the command a request named. */
        const val TRANSFORMED_FROM: String = EventStreamRecord.TRANSFORMED_FROM

        /** The event stream header that names the aggregate id the request gave, when it gave one. */
        const val TRANSFORMED_FROM_ID: String = EventStreamRecord.TRANSFORMED_FROM_ID
    }
}

/**
 * A request as a transformer sees it: decoded, before the command is built. Its identity may be incomplete:
 * [aggregateId] is null when the request named none. The [requestId], the [caller] and the [tenantId] the request's
 * command runs in (the caller's, or the one the request targets) are only read: the command that runs keeps the
 * request id and the caller, and its tenant is decided again for its own type, which may fix another.
 */
@Poko
class CommandInput @InternalWowApi constructor(
    val type: CommandType,
    val body: Any,
    val aggregateId: String?,
    val headers: Map<String, String>,
    val requestId: String,
    val caller: Caller,
    val tenantId: String = caller.tenantId,
) {
    // Its command's type alone, not its body, which holds the command's write-only values.
    override fun toString(): String = "CommandInput(" +
        "type=$type, aggregateId=$aggregateId, headers=$headers, requestId=$requestId, caller=$caller, tenantId=$tenantId)"

    /** This CommandInput with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        type: CommandType = this.type,
        body: Any = this.body,
        aggregateId: String? = this.aggregateId,
        headers: Map<String, String> = this.headers,
        requestId: String = this.requestId,
        caller: Caller = this.caller,
        tenantId: String = this.tenantId,
    ): CommandInput = CommandInput(type, body, aggregateId, headers, requestId, caller, tenantId)

    companion object {
        /** A CommandInput of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(
            type: CommandType,
            body: Any,
            aggregateId: String?,
            headers: Map<String, String>,
            requestId: String,
            caller: Caller,
            tenantId: String = caller.tenantId
        ): CommandInput = CommandInput(type, body, aggregateId, headers, requestId, caller, tenantId)
    }
}

/**
 * The command a transformer sends, and to which aggregate: a [body] of [type], decided by an aggregate the gateway
 * serves, to the aggregate [aggregateId] of that type, with [headers]. The gateway builds the [me.ahoo.wow.api.decide.Command]
 * from it by its usual rules: the scope, the request id and the wait plan are the request's, and the tenant is decided
 * for [type] as for a request of that type ([CommandTransformer]). A null [aggregateId] is allowed only for a command
 * that creates its aggregate, whose id the gateway then generates.
 */
@Poko
class CommandTarget @InternalWowApi constructor(
    val type: CommandType,
    val body: Any,
    val aggregateId: String?,
    val headers: Map<String, String> = emptyMap(),
) {
    init {
        require(type.type.isInstance(body)) { "The body of ${type.name} is a ${body.javaClass.name}." }
        require(aggregateId == null || aggregateId.isNotBlank()) { "An aggregate id, when given, is not blank." }
        val reserved = headers.keys.firstOrNull(::isReservedHeader)
        require(reserved == null) { "Header $reserved is reserved: a transformer may not add it." }
    }

    // Its command's type alone, not its body, which holds the command's write-only values.
    override fun toString(): String = "CommandTarget(" +
        "type=$type, aggregateId=$aggregateId, headers=$headers)"

    companion object {
        /** A CommandTarget of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(
            type: CommandType,
            body: Any,
            aggregateId: String?,
            headers: Map<String, String> = emptyMap()
        ): CommandTarget = CommandTarget(type, body, aggregateId, headers)
    }
}

/**
 * The built-in transformer that finds a command's aggregate by a reserved key: the type, the body and
 * the headers stay as they are, and a request that names no aggregate is sent to the one of [aggregate] holding the
 * [key] of its input in [namespace] ([keys], which look a hold that expired before the `reservation` subscription
 * confirmed it up in the log, #8490), such as changing a password by user name. A request that names
 * an aggregate keeps it; one whose key no aggregate of [aggregate] holds names none, which the gateway refuses as
 * `wow.aggregate.not-found`.
 *
 * The key is looked up in the command's tenant, or across tenants when it was reserved with
 * [ReservationTenancy.SYSTEM]; either way only an owner of [aggregate] in the command's tenant is found, its id
 * read from the owner's fields, so a key held in another tenant finds no aggregate.
 */
internal class ReservationTargetResolver(
    override val input: CommandType,
    private val aggregate: AggregateType,
    private val namespace: String,
    private val keys: KeyReservations,
    private val tenancy: ReservationTenancy = ReservationTenancy.TENANT,
    private val key: (CommandInput) -> String?,
) : CommandTransformer {
    init {
        require(namespace.isNotBlank()) { "A reservation namespace is not blank." }
    }

    override suspend fun transform(input: CommandInput): CommandTarget {
        val id = input.aggregateId ?: key(input)?.let { key ->
            val scope = ReservationScope.of(aggregate, input.tenantId, namespace, tenancy)
            // A key none can hold, empty or no well-formed text, finds no aggregate: the caller's to correct.
            scope.digestOrNull(key)?.let { digest -> keys.find(scope, digest) }
                ?.takeIf { it.type == aggregate && it.tenantId == input.tenantId }?.id
        }
        return CommandTarget(input.type, input.body, id, input.headers)
    }
}

private val RESERVED_HEADER_PREFIXES = listOf("wow-", "wow.")

/** Whether [header] is in the framework's namespace (`Wow-…`, `wow.…`), which only the framework writes. */
internal fun isReservedHeader(header: String): Boolean =
    RESERVED_HEADER_PREFIXES.any { header.startsWith(it, ignoreCase = true) }
