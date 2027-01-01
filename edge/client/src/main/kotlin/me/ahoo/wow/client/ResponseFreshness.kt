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
 * Reports the freshness of the HTTP answers a resumable stream is read from: of an answer, strictly before the first
 * element emitted of it, or when the stream completes in it without one. An answer that gave no element and did not
 * complete the stream, cut, malformed or refused, reports nothing: nobody was given anything of it.
 *
 * A later answer is reported only when it is worse than any reported so far ([rank]): whoever reads the stream is told
 * the worst of what it read, and not that a part of it was fresher.
 */
internal class StreamFreshnessReporter(private val report: (ReadFreshness) -> Unit) {
    /** The freshness of the answer being read, until it is told. */
    private var pending: ReadFreshness? = null

    /** The worst freshness reported so far. */
    private var told: ReadFreshness? = null

    /** An answer of [freshness] begins. */
    fun answered(freshness: ReadFreshness) {
        pending = freshness
    }

    fun <T> collector(downstream: FlowCollector<T>): FlowCollector<T> = FlowCollector { item ->
        tell()
        downstream.emit(item)
    }

    /** The stream completed in the answer being read. */
    fun completed() = tell()

    private fun tell() {
        val next = pending ?: return
        pending = null
        if (told?.let { rank(next) <= rank(it) } == true) return
        told = next
        report(next)
    }

    /** How bad [freshness] is for a reader, the worst last; the order the enum declares its cases in says nothing. */
    private fun rank(freshness: ReadFreshness): Int = when (freshness) {
        ReadFreshness.CURRENT -> 0
        ReadFreshness.UNKNOWN -> 1
        ReadFreshness.REBUILDING -> 2
        ReadFreshness.BEHIND -> 3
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
