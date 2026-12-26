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

package me.ahoo.wow.client

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import me.ahoo.wow.api.read.FreshnessListener
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.api.wire.WowHeaders
import java.net.http.HttpHeaders

/** What a peer answered: a 2xx response's [Ok] (with its parsed [ReadFreshness]), or a [Problem]. */
internal sealed interface Answer<out T> {
    /** [open]: the problem of an attempt before it that may have been carried out, which a stream may leave so. */
    class Ok<T>(
        val value: T,
        val open: PeerProblem? = null,
        val freshness: ReadFreshness = ReadFreshness.UNKNOWN,
    ) : Answer<T>

    class Problem(val problem: PeerProblem) : Answer<Nothing>
}

/** What a streamed exchange answered: SSE [Lines], or a single [Whole] body when a non-SSE 2xx body is allowed. */
internal sealed interface StreamBody {
    class Lines(val lines: Flow<String>) : StreamBody

    class Whole(val body: ByteArray) : StreamBody
}

/**
 * Parses `Wow-Freshness` from HTTP response [headers]; absent, repeated, or unrecognized values answer
 * [ReadFreshness.UNKNOWN].
 */
internal fun freshnessOf(headers: HttpHeaders): ReadFreshness =
    ReadFreshness.parse(headers.allValues(WowHeaders.FRESHNESS).singleOrNull())

/**
 * Tracks opening-response freshness for a resumable HTTP stream and notifies [report] once strictly before the first
 * emitted element or on clean empty completion (never on a failure before answering).
 */
internal class StreamFreshnessReporter(private val report: (ReadFreshness) -> Unit) {
    private var opening: ReadFreshness? = null
    private var reported = false

    fun recordOpening(freshness: ReadFreshness) {
        if (opening == null) opening = freshness
    }

    fun <T> collector(downstream: FlowCollector<T>): FlowCollector<T> = FlowCollector { item ->
        notifyOnce()
        downstream.emit(item)
    }

    fun completed() {
        notifyOnce()
    }

    private fun notifyOnce() {
        if (!reported) {
            reported = true
            report(checkNotNull(opening))
        }
    }
}

/** Composes [next] after this listener in registration order. */
internal fun FreshnessListener?.andThen(next: FreshnessListener): FreshnessListener {
    val prev = this ?: return next
    return FreshnessListener { freshness ->
        prev.read(freshness)
        next.read(freshness)
    }
}
