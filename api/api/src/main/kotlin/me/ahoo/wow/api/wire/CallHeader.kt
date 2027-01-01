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

package me.ahoo.wow.api.wire

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.result.Hop
import java.util.Base64

/**
 * The `Wow-Call` header: the root command a service's synchronous call acts for, a [CallWire], as
 * the base64url (unpadded) of its JSON. One header carries it all, so one rule guards it: the edge takes it from a
 * service identity only, and refuses it from any other caller.
 *
 * It is the framework's own header between its services, opaque to clients. This object is its framing; the JSON of
 * a [CallWire] is Wow's one JSON configuration (`WowJson`), which the API does not depend on.
 */
@InternalWowApi
object CallHeader {
    /** The header's value carrying [json], the JSON of a [CallWire]. */
    fun encode(json: ByteArray): String = ENCODER.encodeToString(json)

    /** The JSON [value] carries; an [IllegalArgumentException] when it is not base64url. */
    fun decode(value: String): ByteArray = try {
        DECODER.decode(value.trim())
    } catch (invalid: IllegalArgumentException) {
        throw IllegalArgumentException("Wow-Call is not base64url: ${invalid.message}", invalid)
    }

    private val ENCODER = Base64.getUrlEncoder().withoutPadding()
    private val DECODER = Base64.getUrlDecoder()
}

/**
 * The root command of a call on the wire ([CallHeader]): its [format], the call's [commandId], the root command's
 * [tenantId], [ownerId] and [spaceId], its [causation] and [operator], the [wait] context a wait that follows the
 * calling saga goes on with, [facts], the root request's facts that propagate (such as `{"app_id":"console"}`), the
 * [actingTenant] the calling saga's execution acts for, which the target decides its type's tenant from (none from a
 * writer that does not say, [tenantId] then counting as named), and the [request] of a caller the call is made for.
 *
 * Two kinds of call carry it, and a root is exactly one of them. The service's own call names its [causation] and no
 * [request]: a saga's call, which acts for the root command its saga derived from, which its own service admitted, or
 * a call the service makes as itself; the target takes it as the service's own derived command. A service's request
 * for a caller (`wow-client` in service mode: its commands and its reads) carries [request] and no causation, as a
 * request at a public port carries none: [tenantId], [ownerId], [spaceId] and [operator] are the caller's own, as the
 * calling service vouches for it, and the target decides it as that caller's request, by its own rules: where it may
 * land (#7509), the aggregate's owner and space, its access policy and the authorizer, and its public port's refusals
 * (#7692). A read runs as that caller too. A root with both, or neither, is malformed.
 *
 * Its reader compares the [format] and refuses a call of another, which a target answers as a malformed request: the
 * call did not run there. A reader that predates [request] requires a [causation], so it refuses a caller's request,
 * which names none, as malformed. A writer that predates it writes every root, a caller's request too, with a causation
 * and no request, which a reader of this release takes as the service's own call (#7692).
 *
 * [sourceAppendId] is the append id of the commit whose handling made the service's own call, null when it names none:
 * the target refuses the call when it holds its request from another commit ([SourceConflictMembers]).
 *
 * Within 10.x, `Wow-Call` evolves additively across adjacent minors (#8637): new members are optional (older readers
 * ignore them; newer readers define absent behaviour), defaulted members are never written as `null`, and removals or
 * meaning changes take two minors (readers first, writers in the next).
 */
@InternalWowApi
data class CallWire(
    val format: Int = FORMAT,
    val commandId: String,
    val tenantId: String,
    val ownerId: String? = null,
    val spaceId: String? = null,
    val causation: Causation? = null,
    val operator: Operator? = null,
    val wait: WaitWire? = null,
    val facts: Map<String, String> = emptyMap(),
    val actingTenant: String? = null,
    val request: RequestWire? = null,
    val sourceAppendId: String? = null,
) {
    @InternalWowApi
    companion object {
        /** The format of this structure. */
        const val FORMAT: Int = 1
    }
}

/**
 * The members of the problem an internal port answers a service's own call with when the target holds its request from
 * another source commit than [CallWire.sourceAppendId]: a 409 without a code or a result, its [SOURCE_CONFLICT] an
 * object that holds [STORED_SOURCE_APPEND_ID], left out when the target records none.
 */
@InternalWowApi
object SourceConflictMembers {
    /** The problem's member that says it is a source conflict. */
    const val SOURCE_CONFLICT: String = "sourceConflict"

    /** The member of [SOURCE_CONFLICT] that names the source commit the target holds the request from. */
    const val STORED_SOURCE_APPEND_ID: String = "storedSourceAppendId"
}

/**
 * The request of a caller a service makes a call for ([CallWire.request]): whether the caller may act across scopes
 * ([crossScope]), as the calling service authenticated it, and the [target] scope the request named, null for none: its
 * tenant as named ([TargetWire.tenantId], null for none) and its scope in full ([TargetWire.ownerId],
 * [TargetWire.spaceId]), the caller's own owner and space where the request names no scope. The target decides
 * whether the caller may name it: it alone knows the targets it reserves.
 *
 * [frameworkRequestId] says that the call's request id (`Wow-Request-Id`) is one the framework derived for a call a
 * decide function sent without one, which the target takes in the framework's namespace (`wow:`). An id the calling
 * code named is never marked, and the target refuses it there, as its public port does (#7692).
 *
 * [tenantLevel] says that the caller reaches its whole tenant, as the calling service's resolver stated it; absent, it
 * is false, so a call that does not say it reaches only what records no owner, where its root has none. A root with an
 * owner that says it is malformed; one without an operator may say it, as the recorded caller of a command the calling
 * service derived does.
 */
@InternalWowApi
data class RequestWire(
    val crossScope: Boolean = false,
    val target: TargetWire? = null,
    val frameworkRequestId: Boolean = false,
    val tenantLevel: Boolean = false,
)

/** A target scope on the wire ([RequestWire.target]): its [tenantId] (null for none), [ownerId] and [spaceId]. */
@InternalWowApi
data class TargetWire(val tenantId: String? = null, val ownerId: String? = null, val spaceId: String? = null)

/**
 * A wait context on the wire, in `Wow-Call` and the cluster channel's messages: the wait's [waitId]
 * on its [origin], the hops it has not reached yet ([remaining]) and its [deadline] in epoch milliseconds.
 */
@InternalWowApi
data class WaitWire(val waitId: String, val origin: Origin, val remaining: List<Hop>, val deadline: Long) {
    /** The node a wait started on: its [node] id and [service]; never its internal address. */
    @InternalWowApi
    data class Origin(val node: String, val service: String)
}
