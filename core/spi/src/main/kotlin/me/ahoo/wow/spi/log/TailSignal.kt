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

package me.ahoo.wow.spi.log

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.annotation.WowSpi

/**
 * What a filtered tail delivers ([FilteredTailLog.tail]), in sequence order: an entry of an aggregate asked for, which
 * is itself the signal ([LogEntry] implements this interface, so a matched entry allocates nothing more), or that the
 * tail went past entries of other aggregates ([Advanced]).
 *
 * No case is added within 10.x, so a `when` over it may name every case.
 */
@WowSpi
sealed interface TailSignal {
    /** How far the tail has come: every entry asked for at or below it was delivered, this signal's own included. */
    val position: LogPosition

    /**
     * The tail read through [position] and holds no entry asked for between the signal before this one and it. A reader
     * moves its checkpoint there, so that it never reads that run again.
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    @WowSpi
    @Poko
    class Advanced @InternalWowApi constructor(override val position: LogPosition) : TailSignal {
        companion object {
            /** An Advanced to [position]; parameters added later come last, with a default. */
            @JvmStatic
            fun of(position: LogPosition): Advanced = Advanced(position)
        }
    }
}
