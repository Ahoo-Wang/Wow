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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.spi.Fatals
import java.io.IOException
import java.net.URI
import kotlin.time.Duration

/**
 * The lookup of [context]'s [port] listed no node, though the resolver reaches the context: nothing was sent. Its
 * message is the detail of the `wow.peer.unavailable` it ends as.
 */
internal class NoNodeListed(context: String, port: Port) :
    IOException("The lookup of $context lists no node on its ${port.name.lowercase()} port now.")

/**
 * The lookup of [context]'s [port] did not end within [bound]: this attempt sent nothing. Its message is the detail of
 * the `wow.peer.unavailable` it ends as when no attempt before it is open ([OpenOutcome.endedBy]).
 */
internal class LookupTimedOut(context: String, port: Port, bound: Duration) :
    IOException("The lookup of $context's ${port.name.lowercase()} port did not end within $bound.")

/**
 * The nodes this resolver lists for [context]'s [port], looked up within [bound]; none while it lists none of a
 * context it [reaches][EndpointResolver.reaches], null for a context it does not reach. Past [bound] the lookup is
 * cancelled and fails as [LookupTimedOut]. An infinite [bound] would end none: [WowClient.DEFAULT_TIMEOUT] stands in.
 *
 * What the resolver fails with is thrown as it is, the same instance: it leaves the timeout's scope as a value, where
 * one thrown across it is a copy. A cancellation is thrown so only when it is the resolver's own; the caller's, and the
 * bound's, end the lookup as theirs.
 *
 * A fatal JVM error in that failure ([Fatals.fatalIn]) comes before all of these and is thrown itself, also when the
 * resolver met it only as it cleaned up, its lookup cancelled: that end drops the value, and the error with it.
 */
internal suspend fun EndpointResolver.nodesWithin(bound: Duration, context: String, port: Port): List<URI>? {
    val finiteBound = if (bound.isFinite()) bound else WowClient.DEFAULT_TIMEOUT
    var fatal: Throwable? = null
    val ended = runCatching {
        withTimeoutOrNull(finiteBound) {
            runCatching { resolveAll(context, port).takeIf { it.isNotEmpty() || reaches(context, port) } }
                .onFailure {
                    fatal = Fatals.fatalIn(it)
                    if (it is CancellationException) ensureActive()
                }
        }
    }
    fatal?.let { throw it }
    val found = ended.getOrThrow() ?: throw LookupTimedOut(context, port, finiteBound)
    return found.getOrThrow()
}
