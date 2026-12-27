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

package me.ahoo.wow.http.ops

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.http.problem.Problem
import me.ahoo.wow.http.problem.ProblemException
import me.ahoo.wow.runtime.node.ParkedKey
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ParkedView
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.tenant.TenantPolicy
import org.springframework.http.HttpStatus
import java.util.Base64

/**
 * The position a parked-entry listing resumes from: after [anchor] (null for the start of the ledger), having already
 * skipped [skip] unreadable entries past it.
 */
internal data class ParkedCursor(val anchor: ParkedKey?, val skip: Int = 0)

/**
 * The cursors of a listing of the parked entries ([parkedRoutes]), stateless so any node of the service can continue a
 * listing across load-balanced requests and restarts without ever naming an entry the caller may not see:
 *
 * - of an entry the page shows, in the clear ([encodeCursor]): whoever holds it has read the entry;
 * - when the per-request scan bound stops on hidden entries ([continuation]): encodes only the last shown entry (or
 *   none if nothing has been shown yet) plus the count of unreadable entries already scanned past it (`p1.<base64url>`).
 */
internal object ParkedCursors {
    /** Prefix for stateless continuation cursors: `.` is in no URL-safe Base64 text, so clear cursors never collide. */
    const val CONTINUATION = "p1."

    /** Upper bound on [ParkedCursor.skip] accepted from a client, bounding ledger key scans per request. */
    const val MAX_SKIP = 100_000

    /** Minimum (and with `limit + 1`, maximum) entries inspected per listing request. */
    const val MIN_SCANNED = 1_000

    /** Encodes a continuation cursor naming only [anchor] (a shown entry or null) and [skip] unreadable entries. */
    fun continuation(anchor: ParkedKey?, skip: Int): String {
        require(skip in 1..MAX_SKIP) { "skip must be in 1..$MAX_SKIP: $skip" }
        val payload = if (anchor == null) skip.toString() else "$skip$NUL${textOf(anchor)}"
        return CONTINUATION + encoder.encodeToString(payload.toByteArray())
    }

    /** Decodes [cursor], clear or continuation; null when malformed or out of bounds. */
    fun read(cursor: String): ParkedCursor? {
        if (!cursor.startsWith(CONTINUATION)) {
            return bytesOf(cursor)?.let { keyOf(String(it)) }?.let { ParkedCursor(it) }
        }
        val bytes = bytesOf(cursor.removePrefix(CONTINUATION)) ?: return null
        val text = String(bytes)
        val sep = text.indexOf(NUL)
        if (sep < 0) {
            val skip = text.toIntOrNull()?.takeIf { it in 1..MAX_SKIP } ?: return null
            return ParkedCursor(anchor = null, skip = skip)
        }
        val skip = text.substring(0, sep).toIntOrNull()?.takeIf { it in 1..MAX_SKIP } ?: return null
        val anchor = keyOf(text.substring(sep + 1)) ?: return null
        return ParkedCursor(anchor = anchor, skip = skip)
    }

    /**
     * Up to [limit] entries after [after] that [readable] allows for [caller], plus the cursor of the next page:
     * plaintext of the last shown entry when another readable entry follows, null at ledger end, or a stateless
     * continuation cursor when the scan bound stops on hidden entries.
     */
    suspend fun page(
        ops: ParkedOps,
        caller: Caller,
        subscription: SubscriptionId?,
        after: ParkedCursor?,
        limit: Int,
        readable: suspend (AggregateRef) -> Boolean,
    ): Pair<List<ParkedView>, String?> {
        val tenant = TenantPolicy.confinedTo(caller)
        var last = after?.anchor
        var skipRemaining = after?.skip ?: 0
        while (skipRemaining > 0) {
            val batch = ops.list(subscription, last, minOf(skipRemaining, ParkedOps.MAX_LIMIT), tenant)
            if (batch.entries.isEmpty()) return emptyList<ParkedView>() to null
            last = keyOf(batch.entries.last())
            skipRemaining -= batch.entries.size
            if (batch.next == null) return emptyList<ParkedView>() to null
        }
        val shown = ArrayList<ParkedView>()
        var anchor = after?.anchor
        var hiddenSinceAnchor = after?.skip ?: 0
        var left = maxOf(limit + 1, MIN_SCANNED)
        while (left > 0) {
            val size = maxOf(limit + 1 - shown.size, ParkedOps.DEFAULT_LIMIT).coerceAtMost(ParkedOps.MAX_LIMIT)
            val read = ops.list(subscription, last, minOf(size, left), tenant)
            if (read.entries.isEmpty()) return shown to null
            for (view in read.entries) {
                if (readable(view.entry.ref)) {
                    if (shown.size == limit) return shown to encodeCursor(keyOf(shown.last()))
                    shown += view
                    anchor = keyOf(view)
                    hiddenSinceAnchor = 0
                } else {
                    hiddenSinceAnchor++
                }
                last = keyOf(view)
            }
            if (read.next == null) return shown to null
            left -= read.entries.size
        }
        return shown to nextCursor(shown, limit, anchor, hiddenSinceAnchor)
    }

    private fun nextCursor(
        shown: List<ParkedView>,
        limit: Int,
        anchor: ParkedKey?,
        hiddenSinceAnchor: Int,
    ): String = when {
        shown.size == limit && hiddenSinceAnchor == 0 -> encodeCursor(keyOf(shown.last()))
        hiddenSinceAnchor in 1..MAX_SKIP -> continuation(anchor, hiddenSinceAnchor)
        shown.isNotEmpty() -> encodeCursor(keyOf(shown.last()))
        else -> throw ProblemException(
            Problem.ofStatus(
                HttpStatus.SERVICE_UNAVAILABLE,
                "Too many consecutive unreadable parked entries ($MAX_SKIP) to continue listing.",
            ),
        )
    }

    private fun keyOf(view: ParkedView): ParkedKey = ParkedKey(view.id, view.entry.ref)
}

/** A listing's cursor in the clear: [key], of an entry the page shows, as URL-safe Base64 of [textOf] it. */
internal fun encodeCursor(key: ParkedKey): String = encoder.encodeToString(textOf(key).toByteArray())

/** [key]'s subscription and aggregate, separated by NUL, which no name or id holds. */
private fun textOf(key: ParkedKey): String {
    val ref = key.ref
    val subscription = key.subscription
    return listOf(subscription.context, subscription.name, ref.type.context, ref.type.name, ref.tenantId, ref.id)
        .joinToString(NUL.toString())
}

/** The key [text] writes as [textOf] does; null for any other text. */
private fun keyOf(text: String): ParkedKey? {
    val part = text.split(NUL).takeIf { it.size == PARTS } ?: return null
    return try {
        ParkedKey(SubscriptionId(part[0], part[1]), AggregateType(part[2], part[3]).ref(part[4], part[5]))
    } catch (_: IllegalArgumentException) {
        null
    }
}

private fun bytesOf(text: String): ByteArray? = try {
    Base64.getUrlDecoder().decode(text)
} catch (_: IllegalArgumentException) {
    null
}

private val encoder: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
private const val NUL = '\u0000'
private const val PARTS = 6
