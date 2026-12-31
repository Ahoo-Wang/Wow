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

package me.ahoo.wow.query.policy

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.manifest.FrameworkErrors
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.error.QueryError
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.spi.auth.Authorization

/**
 * Decides whether a caller may read a model at all, before anything of it is read: a query of any model and any
 * operation (a server-sent stream is its query's), a state read, a trace, and the model's descriptor, its fields and
 * budget, asked as [QueryType.DESCRIBE] before the schema loads. Which rows the caller sees is the
 * aggregate's access policy's ([me.ahoo.wow.api.access.AccessPolicy]), which fields the masks'; this is the role, the
 * application, the entry: whether the caller may read here at all.
 *
 * An authorizer refuses for who is reading, never for what is asked: a caller without a role or an application, not a
 * query that names a field it may not filter by. A refused caller learns nothing of what it asked for, not even
 * whether an aggregate exists.
 *
 * Every caller is asked, on every entry: the public port, a peer's read on the internal port, and in-process code
 * reading as a caller (`QueryApi.of(caller)`); a [service][Caller.service] is asked as any caller, and the authorizer
 * decides. A peer's read for a caller's request is asked as the caller the calling service vouches for, and says so
 * ([ReadAction.vouched]). Trusted in-process code, which reads with no caller, is not asked. A node's authorizers are
 * all asked ([allOf]): [Authorization.Allowed] means this authorizer has no objection, not that the read is allowed
 * whatever the others say. The host asks every bean of this type, in their order.
 *
 * A refusal is answered by its [code][Authorization.Denied.code], `403 wow.auth.forbidden` unless it says
 * otherwise: over HTTP as that problem, in process as the problem thrown.
 */
fun interface ReadAuthorizer {
    suspend fun authorize(caller: Caller, read: ReadAction): Authorization

    companion object {
        /** Allows every read. */
        @JvmField
        val ALLOW_ALL: ReadAuthorizer = ReadAuthorizer { _, _ -> Authorization.Allowed }

        /**
         * [authorizers] as one: asked in their order, the first [Authorization.Denied] is the answer and the rest
         * are not asked; a read every one allows is allowed. [ALLOW_ALL] for none, the authorizer itself for one.
         */
        @JvmStatic
        fun allOf(authorizers: List<ReadAuthorizer>): ReadAuthorizer = when (authorizers.size) {
            0 -> ALLOW_ALL
            1 -> authorizers.single()
            else -> AllOf(authorizers)
        }
    }

    private class AllOf(private val authorizers: List<ReadAuthorizer>) : ReadAuthorizer {
        override suspend fun authorize(caller: Caller, read: ReadAction): Authorization {
            authorizers.forEach { authorizer ->
                val decision = authorizer.authorize(caller, read)
                if (decision is Authorization.Denied) return decision
            }
            return Authorization.Allowed
        }

        override fun toString(): String = "ReadAuthorizer.allOf($authorizers)"
    }
}

/**
 * What a caller reads: [ref] (an aggregate's [QueryModelRef.Snapshot] or [QueryModelRef.Events] model, or a
 * [QueryModelRef.Dataset]), by [operation], from [entry]. A state read and a trace read the
 * [snapshot][QueryModelRef.Snapshot] model, by [QueryType.STATE] and [QueryType.TRACE]: the names
 * `wow.callers.<service>.reads` gives them are `<type>.state`.
 *
 * [vouched] says whether a calling service stated the caller, and no credential of it was proved on this node: a
 * caller's read made through a service's call, a peer's read on the internal port in service mode (#7729), which
 * carries the caller's tenant, scope, subject, reach across scopes and application and no roles or other attribute.
 * Its [entry] is [QueryEntry.HTTP], as on the public port. The calling service's own read, as itself, is not vouched
 * for: this node resolved that service's identity; nor is an in-process read as a caller (`QueryApi.of(caller)`),
 * whoever stated that caller. An authorizer that decides by what a credential proves denies such a caller; the
 * command's authorizer is told the same by `CommandAction.vouched`.
 */
@Poko
class ReadAction @InternalWowApi constructor(
    val ref: QueryModelRef,
    val operation: QueryType,
    val entry: QueryEntry,
    /** Whether a calling service stated this caller, and no credential of it was proved on this node. */
    val vouched: Boolean = false,
) {
    companion object {
        /** A ReadAction of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(
            ref: QueryModelRef,
            operation: QueryType,
            entry: QueryEntry,
            vouched: Boolean = false,
        ): ReadAction = ReadAction(ref, operation, entry, vouched)
    }
}

/**
 * A read a [ReadAuthorizer] refused: the problem of the authorizer's [errorCode] with its [message], and no violation,
 * since a refusal is about who reads, never about what the request asks (#7029).
 */
internal class ReadDeniedException(override val errorCode: String, override val message: String) :
    RuntimeException(message), QueryError

/**
 * Asks this authorizer whether [caller] may make [read], and throws its refusal as the problem of its code
 * ([ReadDeniedException]); trusted in-process code, which reads with no caller, is not asked.
 */
internal suspend fun ReadAuthorizer.authorizeOrThrow(caller: QueryCaller, read: () -> ReadAction) {
    if (this === ReadAuthorizer.ALLOW_ALL) return
    val who = caller.caller ?: return
    val decision = authorize(who, read())
    if (decision is Authorization.Denied) {
        throw ReadDeniedException(decision.code, decision.message)
    }
}

/**
 * Asks this authorizer whether [caller] may make [read]; trusted in-process code, which reads with no caller, is
 * allowed. A refusal nobody decided ([isUndecided]) is thrown ([undecidedRead]) and not answered as `false`: a catalog
 * that left the model out would say that there is none for this caller, while the authorizer is only down.
 */
internal suspend fun ReadAuthorizer.allows(caller: QueryCaller, read: () -> ReadAction): Boolean {
    if (this === ReadAuthorizer.ALLOW_ALL) return true
    val who = caller.caller ?: return true
    val decision = authorize(who, read())
    if (decision is Authorization.Denied && isUndecided(decision.code)) {
        throw undecidedRead(decision.code)
    }
    return decision is Authorization.Allowed
}

/**
 * Whether a refusal with [code] says that nobody could decide, not that the caller was refused: a framework code whose
 * status asks for a later try (429 or 5xx), or one this version does not know, as a newer node may answer. An
 * application's own code is always a decision.
 */
internal fun isUndecided(code: String): Boolean {
    val status = FrameworkErrors.BY_CODE[code]?.status ?: return code.startsWith(FrameworkCodes.PREFIX)
    return status >= SERVER_ERROR_STATUS || status == RATE_LIMITED_STATUS
}

/**
 * The refusal of a read that nobody decided, for a caller who may not be told whether the model exists: it says [code]
 * and not the model, and so does the log.
 */
internal fun undecidedRead(code: String): ReadDeniedException {
    logger.warn { "Read authorization could not be decided: [$code]." }
    return ReadDeniedException(code, UNDECIDED_MESSAGE)
}

/** What a caller is told of a read nobody could decide on: no name of what was asked for. */
internal const val UNDECIDED_MESSAGE: String = "Authorization could not be decided."

private const val SERVER_ERROR_STATUS = 500
private const val RATE_LIMITED_STATUS = 429

private val logger = KotlinLogging.logger {}
