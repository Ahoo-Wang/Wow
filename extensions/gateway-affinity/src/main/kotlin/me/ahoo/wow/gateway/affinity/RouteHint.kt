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

package me.ahoo.wow.gateway.affinity

import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.spi.log.Partitioner

/**
 * Parsed slow-path `Wow-Route-Hint` response header: `c=<context>;s=<slot>;m=<modulus>;o=<ownerNode>`.
 *
 * Carries strictly logical routing metadata — never IP addresses, ports, or tenant identifiers.
 */
@ExperimentalWowApi
class RouteHint(
    val context: String,
    val slot: Int,
    val modulus: Int,
    val ownerNode: String,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is RouteHint &&
            context == other.context &&
            slot == other.slot &&
            modulus == other.modulus &&
            ownerNode == other.ownerNode

    override fun hashCode(): Int {
        var result = context.hashCode()
        result = 31 * result + slot
        result = 31 * result + modulus
        result = 31 * result + ownerNode.hashCode()
        return result
    }

    override fun toString(): String =
        "RouteHint(context=$context, slot=$slot, modulus=$modulus, ownerNode=$ownerNode)"
}

/**
 * Strict parser for the compact `Wow-Route-Hint` wire format:
 * - Forwarded owner hint: `c=<context>;s=<slot>;m=<modulus>;o=<ownerNode>`
 * - Lifecycle unavailability signal (503 standby/starting/closing): `state=unavailable`
 */
@ExperimentalWowApi
object RouteHintParser {
    /** Wire value emitted on node lifecycle 503 responses (`wow.node.standby` / `starting` / `closing`). */
    const val STATE_UNAVAILABLE: String = "state=unavailable"

    private const val MAX_HEADER_LENGTH = 512
    private const val MAX_CONTEXT_LENGTH = 128
    private const val MAX_OWNER_LENGTH = 256
    private const val MIN_PRINTABLE_ASCII = 0x21
    private const val MAX_PRINTABLE_ASCII = 0x7E

    /** Returns `true` when [raw] carries the node lifecycle unavailability signal `state=unavailable`. */
    fun isUnavailableState(raw: String?): Boolean = raw != null && raw.trim() == STATE_UNAVAILABLE

    /** Parses [raw] into a validated [RouteHint], or returns `null` when malformed or out of range. */
    fun parse(raw: String?): RouteHint? {
        if (raw.isNullOrEmpty() || raw.length > MAX_HEADER_LENGTH) {
            return null
        }
        val fields = ParsedFields()
        var start = 0
        while (start <= raw.length) {
            val end = raw.indexOf(';', start).let { if (it < 0) raw.length else it }
            if (!parseSegment(raw, start, end, fields)) {
                return null
            }
            if (end == raw.length) break
            start = end + 1
        }
        return fields.toRouteHint()
    }

    private fun parseSegment(raw: String, start: Int, end: Int, fields: ParsedFields): Boolean {
        val eq = raw.indexOf('=', start)
        if (eq <= start || eq >= end) return false
        val key = raw.substring(start, eq).trim()
        val value = raw.substring(eq + 1, end).trim()
        return when (key) {
            "c" -> fields.setContext(value.takeIf { isValidToken(it, MAX_CONTEXT_LENGTH) })
            "s" -> fields.setSlot(parseNonNegativeInt(value))
            "m" -> fields.setModulus(parseNonNegativeInt(value))
            "o" -> fields.setOwner(value.takeIf { isValidToken(it, MAX_OWNER_LENGTH) })
            else -> false
        }
    }

    private fun parseNonNegativeInt(value: String): Int? {
        if (value.isEmpty() || value.length > 5) return null
        var result = 0
        for (i in 0 until value.length) {
            val digit = value[i] - '0'
            if (digit !in 0..9) return null
            result = result * 10 + digit
        }
        return result
    }

    private fun isValidToken(value: String, maxLength: Int): Boolean {
        if (value.isEmpty() || value.length > maxLength) return false
        for (i in 0 until value.length) {
            val ch = value[i]
            if (ch.code !in MIN_PRINTABLE_ASCII..MAX_PRINTABLE_ASCII || ch == ';' || ch == '=') {
                return false
            }
        }
        return true
    }

    private class ParsedFields {
        private var context: String? = null
        private var slot: Int = -1
        private var modulus: Int = -1
        private var owner: String? = null

        fun setContext(value: String?): Boolean {
            if (value == null || context != null) return false
            context = value
            return true
        }

        fun setSlot(value: Int?): Boolean {
            if (value == null || slot != -1) return false
            slot = value
            return true
        }

        fun setModulus(value: Int?): Boolean {
            if (value == null || modulus != -1) return false
            modulus = value
            return true
        }

        fun setOwner(value: String?): Boolean {
            if (value == null || owner != null) return false
            owner = value
            return true
        }

        fun toRouteHint(): RouteHint? {
            val resolvedContext = context ?: return null
            val resolvedOwner = owner ?: return null
            if (slot !in 0 until Partitioner.SLOTS || !Partitioner.isValidPartitions(modulus)) {
                return null
            }
            return RouteHint(
                context = resolvedContext,
                slot = slot,
                modulus = modulus,
                ownerNode = resolvedOwner,
            )
        }
    }
}
