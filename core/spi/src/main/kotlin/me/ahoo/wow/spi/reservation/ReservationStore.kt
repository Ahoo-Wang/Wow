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

package me.ahoo.wow.spi.reservation

import me.ahoo.wow.api.annotation.WowSpi

/**
 * Where the reserved keys are kept: uniqueness across aggregate instances, such as a user name unique within a tenant
 * (documentation/designs/01-programming-model.md §7; 9.x `PrepareKey`).
 *
 * A key has one row, a text, under its [ReservationScope] and its digest ([ReservationScope.digestOf]). A store never
 * sees the key itself, an email or a user name: both members refuse a text that is no digest before they read or write
 * anything ([ReservationKey.requireDigest]). The aggregate type is the unit of placement: its reservations live with
 * its log.
 *
 * A store decides nothing: it keeps the text as it is and never reads into it. Who holds a key, who may take it and
 * when a hold expires is one rule for every store, Wow's own over these two members and the log, so a store needs no
 * clock, and a member a later version adds to the text survives every store.
 *
 * It keeps the rules every port of a [Store][me.ahoo.wow.spi.store.Store] keeps.
 */
@WowSpi
interface ReservationStore {
    /**
     * The row of the key of [digest] in [scope], its text as [replace] wrote it, or null when it has none. With
     * [majority], what it answers is what a majority of the store's servers holds, so that no failover takes it back: a
     * store whose every read answers that passes it over.
     */
    suspend fun read(scope: ReservationScope, digest: String, majority: Boolean = false): String?

    /**
     * Replaces the row of the key of [digest] in [scope] by [after], in one atomic step, and only while its text is
     * still [before], compared character by character: a null [before] inserts a row where none is, a null [after]
     * deletes it, and both null is refused.
     *
     * @return whether it replaced the row; false when the row is something else by now, which leaves it as it is.
     */
    suspend fun replace(scope: ReservationScope, digest: String, before: String?, after: String?): Boolean
}
