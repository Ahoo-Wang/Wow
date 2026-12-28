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

package me.ahoo.wow.spi.observation

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi

/**
 * A snapshot of an aggregate of [type] on the snapshot store [store] (`wow.stores.<name>`) that does not go with the
 * aggregate's log, for [reason], so the node does not go on from it: a store restored to another point in time than the
 * log leaves such snapshots. It names the type alone, never the aggregate, a version or a value.
 */
@WowSpi
class SnapshotRejected @InternalWowApi constructor(
    val type: AggregateType,
    val store: String,
    val reason: Reason,
) : ObservedEvent() {
    override fun fields() = listOf("type" to type, "store" to store, "reason" to reason)

    /**
     * Why a snapshot was rejected.
     *
     * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
     */
    enum class Reason(val value: String) {
        /** Its content cannot be decoded. */
        UNDECODABLE("undecodable"),

        /** The log's history up to its version is not the one it was taken of. */
        DIVERGED("diverged"),

        /** Its version is past the last one in the log. */
        AHEAD("ahead"),
    }
}
