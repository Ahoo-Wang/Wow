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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.observation.traceContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Per-request coroutine-context slot populated exclusively on [PartitionedRouter]'s cross-node forwarding slow path
 * when the authoritative partition owner settles the command.
 *
 * Local partition hits never look up or mutate this element. The public HTTP edge installs a [RoutingHintSlot] only
 * when `wow.http.route-hint.enabled` is turned on, then for every command it does not stream, a local hit's too, and
 * attaches [value] as [HEADER] only on non-streamed `200 OK` command responses (`COMMITTED`, `SNAPSHOT`, or `HANDLED`).
 */
@InternalWowApi
class RoutingHintSlot : AbstractCoroutineContextElement(Key) {
    /** Formatted `Wow-Route-Hint` value (`c=<context>;s=<slot>;m=<modulus>;o=<ownerNode>`), or null. */
    @Volatile
    var value: String? = null
        private set

    /**
     * Records an authoritative forwarding hint for [context], [slot] (in `0 until Partitioner.SLOTS`), [modulus]
     * (power-of-two partition count in `1..Partitioner.SLOTS`), and [ownerNode]. Rejects any [context] or [ownerNode]
     * that is blank, longer than [MAX_TOKEN_LENGTH], or contains whitespace, `;`, `=`, or non-printable ASCII
     * characters so no malformed identifier can corrupt the wire format or inject HTTP headers.
     */
    fun record(context: String, slot: Int, modulus: Int, ownerNode: String) {
        if (slot !in 0 until Partitioner.SLOTS) return
        if (modulus !in 1..Partitioner.SLOTS || (modulus and (modulus - 1)) != 0) return
        if (!isValidToken(context) || !isValidToken(ownerNode)) return
        value = "c=$context;s=$slot;m=$modulus;o=$ownerNode"
    }

    @InternalWowApi
    companion object Key : CoroutineContext.Key<RoutingHintSlot> {
        /** HTTP response header carrying the passive mismatch routing hint. */
        const val HEADER: String = "Wow-Route-Hint"

        /**
         * HTTP response header value emitted on node-level `503` refusals (`NODE_STANDBY`, `NODE_STARTING`,
         * `NODE_CLOSING`) when `wow.http.route-hint.enabled` is on, letting an upstream gateway cool down
         * non-writable nodes without buffering response bodies or penalizing transient storage `503`s.
         */
        const val UNAVAILABLE_VALUE: String = "state=unavailable"

        private const val MAX_TOKEN_LENGTH = 256
        private const val MIN_VISIBLE_ASCII = 0x21
        private const val MAX_VISIBLE_ASCII = 0x7E

        internal fun isValidToken(token: String): Boolean {
            if (token.isEmpty() || token.length > MAX_TOKEN_LENGTH) return false
            for (i in 0 until token.length) {
                val code = token[i].code
                if (code !in MIN_VISIBLE_ASCII..MAX_VISIBLE_ASCII || code == ';'.code || code == '='.code) {
                    return false
                }
            }
            return true
        }
    }
}

/**
 * The coroutine context elements a command execution inherits from its waiting caller across a detached execution
 * scope: the active trace context plus any installed [RoutingHintSlot]. Allocates nothing when no slot is installed.
 */
internal fun CoroutineContext.executionExtras(): CoroutineContext {
    val trace = traceContext
    val hint = this[RoutingHintSlot] ?: return trace
    return if (trace === EmptyCoroutineContext) hint else trace + hint
}
