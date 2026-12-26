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

package me.ahoo.wow.spi.subscription

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi

/**
 * A group of partitions whose nodes share them, by its [service] and its [name] within the service: the nodes of a
 * service share the partitions of each of its contexts' logs, each one group, and of each topic its subscriptions
 * read. A checkpoint store and a lease store keep the two as columns, one per dimension, and compare each for equality
 * only; a member record lists the groups it serves by [name] alone, the record being of the service already.
 *
 * [name] is opaque and never parsed: `<context>` for a context's log, whose checkpoints each of its log groups keeps in
 * its own store, `topic:<topic>` for a topic's partitions, `topic-partitions:<topic>` for the durable partition count
 * each of a topic's subscriptions has reached, `intake:<context>` for the checkpoints of a context's command intake,
 * `snapshot-stores:<context>` for which subscription writes which of a context's snapshot tables, and the names of the
 * runtime's own maintenance leases. [service] is `''` for a group a tool owns (migrate-data's cut-over and its locks),
 * which no node can have: a node's service is a name of letters, digits, `.`, `_` and `-`, checked at its start.
 *
 * Construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
class LeaseGroup @InternalWowApi constructor(val service: String, val name: String) {
    init {
        require(name.isNotBlank()) { "A lease group has a name." }
    }

    /**
     * The group as logs and messages print it, `<service>/<name>`, or [name] alone for a tool's own group: never
     * stored, and never read back.
     */
    val display: String get() = if (service.isEmpty()) name else "$service/$name"

    override fun equals(other: Any?): Boolean =
        this === other || other is LeaseGroup && service == other.service && name == other.name

    override fun hashCode(): Int = 31 * service.hashCode() + name.hashCode()

    override fun toString(): String = "LeaseGroup(service=$service, name=$name)"

    companion object {
        /** The group [name] of [service]; parameters added later come last, with a default. */
        @JvmStatic
        fun of(service: String, name: String): LeaseGroup = LeaseGroup(service, name)
    }
}
