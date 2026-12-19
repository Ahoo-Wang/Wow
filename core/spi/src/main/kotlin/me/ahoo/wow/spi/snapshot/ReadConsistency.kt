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

package me.ahoo.wow.spi.snapshot

import me.ahoo.wow.api.annotation.WowSpi

/**
 * Consistency preference for an opt-in [SnapshotStore] read.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
@WowSpi
enum class ReadConsistency {
    /**
     * Strict linearizable read observing every commit acknowledged before the read started. The default everywhere,
     * including every command write path and default state read.
     */
    LINEARIZABLE,

    /**
     * Bounded-staleness read that may be served from a nearby replica without a leader round trip on backends that
     * support follower reads; backends without follower reads fall back to [LINEARIZABLE]. Strictly opt-in for
     * read-only paths that tolerate bounded staleness.
     */
    BOUNDED_STALE,
}
