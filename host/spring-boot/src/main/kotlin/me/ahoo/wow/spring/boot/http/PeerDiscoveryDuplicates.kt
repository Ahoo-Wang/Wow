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

package me.ahoo.wow.spring.boot.http

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.spi.peer.PeerDiscovery

/**
 * Two or more peer discoveries of one [type] from one [source], the classpath or the application's beans, which
 * [PeerDiscoveries.load] found ([found], in order): the one of the type it keeps is [used], the last of all sources,
 * as a provider of another source takes no part (a bean taking the place of the classpath's).
 */
internal class PeerDiscoveryDuplicate(
    val type: String,
    val source: String,
    val found: List<PeerDiscovery>,
    val used: PeerDiscovery,
) {
    /**
     * What the node says of it: the type, each discovery found with its source, and the one used: the last of them,
     * or one of another source in their place.
     */
    val message: String
        get() = "The ${source}s ${found.map(::nameOf)} are all peer discoveries of the type $type; " +
            if (found.any { it === used }) {
                "${nameOf(used)} is used, the last one found. Keep one of them."
            } else {
                "${nameOf(used)} is used in their place."
            }

    companion object {
        private val logger = KotlinLogging.logger {}

        /**
         * The duplicates among [providers] of [source], each type once, the one used of each from [used]. A type
         * [used] does not hold (a provider whose type changed between two reads) is passed over: this only reports.
         */
        fun of(
            providers: List<PeerDiscovery>,
            source: String,
            used: Map<String, PeerDiscovery>,
        ): List<PeerDiscoveryDuplicate> = providers.groupBy { it.type }
            .filterValues { it.size > 1 }
            .mapNotNull { (type, found) -> used[type]?.let { PeerDiscoveryDuplicate(type, source, found, it) } }

        /**
         * The one place that decides what a duplicate does: a WARN for each, the node going on with the one used
         * (#7517). A refusal, as the stores refuse two providers of one type, would throw here instead.
         */
        fun report(duplicates: List<PeerDiscoveryDuplicate>) {
            duplicates.forEach { duplicate -> logger.warn { duplicate.message } }
        }

        private fun nameOf(discovery: PeerDiscovery): String = discovery.javaClass.name
    }
}
