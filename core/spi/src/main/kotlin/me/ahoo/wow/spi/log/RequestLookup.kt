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
 * What a log holds under a request key ([EventLog.findByRequestId], [EventLog.voidRequest]): the stream committed for
 * the request, which is itself the answer ([EventStreamRecord] implements this interface, so a committed answer
 * allocates nothing), or [Voided].
 *
 * No case is added within 10.x, so a `when` over it may name every case.
 */
@WowSpi
sealed interface RequestLookup {
    /**
     * The request was voided ([EventLog.voidRequest]) before any stream of it committed: none ever will. Its key is
     * held by the void, which is not a stream, and an append of the request answers [AppendOutcome.Voided].
     *
     * [sourceAppendId] is the source of the command the void that holds the key was written for
     * ([EventStreamRecord.sourceAppendId]), the first one's when the request was voided again; null when it had none.
     *
     * Construct one with [of]; the constructor is internal to Wow.
     */
    @Poko
    class Voided @InternalWowApi constructor(val sourceAppendId: String?) : RequestLookup {
        init {
            require(sourceAppendId == null || sourceAppendId.isNotBlank()) { "A void's sourceAppendId is never blank." }
        }

        companion object {
            /** A Voided of [sourceAppendId], null when the command had none. */
            @JvmStatic
            fun of(sourceAppendId: String?): Voided = Voided(sourceAppendId)
        }
    }
}
