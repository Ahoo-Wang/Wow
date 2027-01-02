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

package me.ahoo.wow.simulation

import java.security.MessageDigest
import java.util.HexFormat

/**
 * What a run did, in order: a run's invariants are decided from it alone. [step] orders the events (the
 * scheduler's one thread makes them one at a time), [at] is the virtual time in milliseconds, [node] the node it
 * happened on (the arrival node for a caller's events).
 */
sealed interface Event {
    val step: Long
    val at: Long
    val node: Int
}

/** A fault the run injected: [kind] and what it names. */
data class Fault(
    override val step: Long,
    override val at: Long,
    override val node: Int,
    val kind: String,
) : Event

/** A seam that drew a latency or yields: the scheduling choices a shrunk scenario shows. */
data class Seam(
    override val step: Long,
    override val at: Long,
    override val node: Int,
    val name: String,
    val latency: Long,
    val yields: Int,
) : Event

/** The events of a run, in step order. */
class History {
    private val events = ArrayList<Event>()
    private var next = 0L

    /** Records the event [make] builds from the next step. */
    fun record(make: (step: Long) -> Event) {
        events += make(next++)
    }

    /** Every event, in step order. */
    val all: List<Event> get() = events

    /** One line per event. */
    fun lines(): List<String> = events.map { it.toString() }

    /** A digest of every event: two runs of one tape give the same one. */
    fun digest(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        events.forEach { digest.update("$it\n".toByteArray()) }
        return HexFormat.of().formatHex(digest.digest())
    }
}
