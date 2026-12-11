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

package me.ahoo.wow.ops.server.topology

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/**
 * The topology's settings, `wow.ops.topology.*`: the contexts whose Manifests `GET /ops/topology/manifests` relays.
 * Each context this service does not serve itself is read as a peer described by its Manifest, so it is registered
 * with `wow.peers.<context>.contract: manifest` (and its address); one that is not answers as unavailable.
 */
@ConfigurationProperties(prefix = TopologyProperties.PREFIX)
class TopologyProperties(
    /** The contexts the topology draws, in the order it lists them; none by default. */
    var contexts: List<String> = emptyList(),
    /** How long the read of one context's Manifest may take before that context is answered as unavailable. */
    var readTimeout: Duration = DEFAULT_READ_TIMEOUT,
) {
    init {
        contexts.forEachIndexed { index, context ->
            require(context.isNotBlank()) {
                "$PREFIX.contexts[$index] is blank: name a context, or remove the entry."
            }
            require('.' !in context) {
                "$PREFIX.contexts[$index] '$context' holds a dot: name the context alone (a context name has none), " +
                    "not one of its aggregates."
            }
        }
        val repeated = contexts.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        require(repeated.isEmpty()) {
            "$PREFIX.contexts lists ${repeated.joinToString { "'$it'" }} more than once: list each context once."
        }
        require(!readTimeout.isZero && !readTimeout.isNegative) {
            "$PREFIX.read-timeout '$readTimeout' is not positive: give a positive duration, such as 5s."
        }
    }

    companion object {
        const val PREFIX: String = "wow.ops.topology"

        /** The default bound of a context's read: 5 seconds. */
        val DEFAULT_READ_TIMEOUT: Duration = Duration.ofSeconds(5)
    }
}
