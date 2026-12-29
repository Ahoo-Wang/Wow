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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.naming.NameRules
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.spi.config.configCheck
import me.ahoo.wow.spi.config.peerContextKey

/**
 * Which peer hosts a dataset, as `wow.peers.<context>.datasets` lists them: a peer that hosts datasets answers them at
 * its own dataset routes, whatever context they name. The most specific entry names the host: the dataset's own
 * (`<context>.<dataset>`), else its context's (`<context>.*`), else every dataset's (`*`).
 */
@InternalWowApi
class DatasetHosts private constructor(private val peers: Map<String, String>) {
    /** The peer listed as the host of [name]; null when no entry covers it. */
    fun of(name: DatasetName): String? = peers["$name"] ?: peers["${name.context}$ANY_OF_CONTEXT"] ?: peers[ANY]

    @InternalWowApi
    companion object {
        private const val ANY = "*"
        private const val ANY_OF_CONTEXT = ".*"

        /** No peer hosts a dataset of another context. */
        @JvmField
        val NONE: DatasetHosts = DatasetHosts(emptyMap())

        /**
         * The hosts [listed] names, each peer with its entries. An entry of another form, one a peer lists twice, and
         * one two peers list, which would leave the host to their order, are refused.
         */
        @JvmStatic
        fun of(listed: Map<String, List<String>>): DatasetHosts {
            val peers = LinkedHashMap<String, String>()
            listed.forEach { (peer, entries) ->
                val key = "${peerContextKey(peer)}.datasets"
                entries.forEach { entry ->
                    configCheck(
                        isEntry(entry),
                        key,
                        entry,
                        "List each dataset the peer hosts as $ANY, <context>$ANY_OF_CONTEXT or <context>.<dataset>, " +
                            "each name following the dataset naming rule.",
                    ) { "$key lists \"$entry\", which names no dataset." }
                    val other = peers.putIfAbsent(entry, peer)
                    configCheck(other != peer, key, entry, "List it once.") {
                        "$key lists \"$entry\" twice for the peer $peer."
                    }
                    configCheck(other == null, key, entry, "Leave it to the one peer that hosts it.") {
                        "Both peers $other and $peer list \"$entry\" in their datasets."
                    }
                }
            }
            return if (peers.isEmpty()) NONE else DatasetHosts(peers)
        }

        private fun isEntry(entry: String): Boolean = when {
            entry == ANY -> true
            entry.endsWith(ANY_OF_CONTEXT) -> NameRules.nameProblem(entry.removeSuffix(ANY_OF_CONTEXT)) == null
            else -> datasetOf(entry) != null
        }

        private fun datasetOf(entry: String): DatasetName? = try {
            DatasetName.parse(entry)
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
