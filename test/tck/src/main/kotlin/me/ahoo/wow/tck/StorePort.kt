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

package me.ahoo.wow.tck

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi

/**
 * A port of a [Store][me.ahoo.wow.spi.store.Store], as [StoreTck.laterFormat] is asked for it.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
@WowSpi
enum class StorePort {
    /** The event log, a structure an aggregate type. */
    LOG,

    /** The snapshots, a structure an aggregate type. */
    SNAPSHOTS,

    /** The timers, a structure an aggregate type. */
    TIMERS,

    /** The checkpoints of the store's subscriptions. */
    CHECKPOINTS,

    /** The leases of the store's groups. */
    LEASES,

    /** The failure ledger. */
    LEDGER,

    /** The reservations, a structure an aggregate type. */
    RESERVATIONS,
}

/**
 * A structure of a store recorded in a later format than this version of Wow reads, as [StoreTck.laterFormat] leaves it.
 *
 * [structure] is its name, which a refusal of it says; [restore] records it in its own format again, which the kit
 * calls once the case ran, since other tests may share the storage. [positionsApart] says that the log answers a
 * partition's `head`, `heads` and `frontier` from counters it keeps apart, whose format it checks as it opens, and
 * never reads [structure] for them, as PostgreSQL's does: the kit then holds them to the right answer instead of the
 * refusal.
 */
@WowSpi
class LaterFormat @InternalWowApi constructor(
    val structure: String,
    val positionsApart: Boolean,
    val restore: () -> Unit,
) {
    override fun toString(): String = "LaterFormat(structure=$structure, positionsApart=$positionsApart)"

    companion object {
        /** A LaterFormat of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        fun of(structure: String, positionsApart: Boolean = false, restore: () -> Unit): LaterFormat =
            LaterFormat(structure, positionsApart, restore)
    }
}
