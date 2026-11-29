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

package me.ahoo.wow.runtime.wait

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.spi.wait.Origin

/**
 * Delivers a wait signal to the node a wait started on.
 *
 * Signals are an observation, not part of correctness: a lost one costs the waiter a timeout, never a fact. So a
 * sender is best effort and must not hold up its caller (a subscription that has just handled an entry, or the node
 * that executed a derived command): a sender that crosses the network queues and returns, and drops what it cannot
 * deliver instead of retrying.
 *
 * A signal is worth delivering until its wait's [deadline][me.ahoo.wow.spi.wait.WaitContext.deadline] and no longer:
 * a sender gives a signal that long, so an origin that is slow to take it, under load, still ends its
 * wait, and drops one whose wait is over.
 */
@InternalWowApi
fun interface SignalSender {
    /** Delivers [signal] to [origin], while its wait lasts: until [deadline], in epoch milliseconds. */
    suspend fun send(origin: Origin, signal: WaitSignal, deadline: Long)

    /**
     * Delivers [signals] to [origin] together and in their order, while their wait lasts: results a wait must take in
     * that order, such as the hop a duplicate reached before its commit, which ends its wait (#7324). A sender that
     * crosses the network sends them in one request, so two requests cannot reorder them; by default, one after the
     * other.
     */
    suspend fun sendAll(origin: Origin, signals: List<WaitSignal>, deadline: Long) {
        signals.forEach { send(origin, it, deadline) }
    }

    @InternalWowApi
    companion object {
        /** Sends nothing: no one waits on this node's signals. */
        val NONE: SignalSender = SignalSender { _, _, _ -> }
    }
}

/**
 * The in-process [SignalSender]: a signal whose origin is this [node] of this [service] goes straight to its
 * [registry]; any other goes to [remote], the sender to other nodes' internal signal entries (and 6.6),
 * which drops it by default.
 *
 * A node id is unique within its service only (its lease groups are the service's), so two services may both have a
 * `node-1` when their ids are configured: the origin's service must match too, or a signal for another
 * service's wait would be dropped here. Without a [service], the node id alone decides, for a node that serves no
 * other service's waits.
 */
@InternalWowApi
class LocalSignalSender(
    private val node: String,
    private val registry: WaitRegistry,
    private val service: String? = null,
    private val remote: SignalSender = DROP,
) : SignalSender {
    override suspend fun send(origin: Origin, signal: WaitSignal, deadline: Long) {
        if (isHere(origin)) {
            registry.signal(signal)
        } else {
            remote.send(origin, signal, deadline)
        }
    }

    override suspend fun sendAll(origin: Origin, signals: List<WaitSignal>, deadline: Long) {
        if (isHere(origin)) {
            signals.forEach { registry.signal(it) }
        } else {
            remote.sendAll(origin, signals, deadline)
        }
    }

    private fun isHere(origin: Origin): Boolean = origin.node == node && (service == null || origin.service == service)

    private companion object {
        val logger = KotlinLogging.logger {}

        val DROP = SignalSender { origin, signal, _ ->
            logger.debug { "No sender to ${origin.node}; dropping the signal of wait ${signal.waitId}." }
        }
    }
}
