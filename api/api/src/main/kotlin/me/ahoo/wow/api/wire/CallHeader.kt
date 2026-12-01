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
 * Two kinds of call carry it. A saga's call ([request] null) acts for the root command its saga derived from, which its
 * own service admitted: the target takes it as the service's own derived command. A service's request for a caller
 * (`wow-client` in service mode: its commands and its reads) carries [request]: [tenantId], [ownerId], [spaceId] and
 * [operator] are then the caller's own, as the calling service authenticated it. The target decides by its own rules
 * whether that caller may send the command there and where it lands: its reserved subjects, the caller's reach or a
 * target it reserves, a type's fixed tenant, the platform tenant (#7509). It then runs the command as the service's own
 * derived command, as a saga's call: under the root's causation and with no caller recorded, so neither the
 * aggregate's owner and space, nor its access policy, nor the authorizer asks anything of the caller (#7692). A read
 * runs as that caller, its scope and access policies restricting it.
 *
 * Its reader compares the [format] and refuses a call of another, which a target answers as a malformed request: the
 * call did not run there. A reader of the release before [request] drops it, as any member it does not know.
 */
@InternalWowApi
data class CallWire(
    val format: Int = FORMAT,
    val commandId: String,
    val tenantId: String,
    val ownerId: String? = null,
    val spaceId: String? = null,
    val causation: Causation,
    val operator: Operator? = null,
    val wait: WaitWire? = null,
    val facts: Map<String, String> = emptyMap(),
    val actingTenant: String? = null,
    val request: RequestWire? = null,
) {
    @InternalWowApi
    companion object {
        /** The format of this structure. */
        const val FORMAT: Int = 1
    }
}

/**
 * The request of a caller a service makes a call for ([CallWire.request]): whether the caller may act across scopes
 * ([crossScope]), as the calling service authenticated it, and the [target] scope the request named, null for none: its
 * tenant as named ([TargetWire.tenantId], null for none) and its scope as `Wow-Scope` writes it, the caller's own where
 * the request names none. The target decides whether the caller may name it: it alone knows the targets it reserves.
 */
@InternalWowApi
data class RequestWire(val crossScope: Boolean = false, val target: TargetWire? = null)

/** A target scope on the wire ([RequestWire.target]): its [tenantId] (null for none), [ownerId] and [spaceId]. */
@InternalWowApi
data class TargetWire(val tenantId: String? = null, val ownerId: String? = null, val spaceId: String? = null)

/**
 * A wait context on the wire, in `Wow-Call` and the cluster channel's messages: the wait's [waitId]
 * on its [origin], the hops it has not reached yet ([remaining]) and its [deadline] in epoch milliseconds.
 */
@InternalWowApi
data class WaitWire(val waitId: String, val origin: Origin, val remaining: List<Hop>, val deadline: Long) {
    /** The node a wait started on: its [node] id, internal [address] and [service]. */
    @InternalWowApi
    data class Origin(val node: String, val address: String, val service: String)
}
