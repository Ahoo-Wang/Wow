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

package me.ahoo.wow.runtime.subscription

import me.ahoo.wow.api.annotation.InternalWowApi

/** What a retry of a parked aggregate came to ([SubscriptionRuntime.retry]). */
@InternalWowApi
enum class RetryOutcome {
    /** It handled the aggregate's parked entries, and the aggregate is no longer parked. */
    RESOLVED,

    /** The aggregate is still parked: the retry failed again, can only be skipped, or a skip of it runs. */
    PARKED,

    /** The aggregate was not parked. */
    NOT_PARKED,

    /** This runtime does not run the aggregate's partition here (now): its owner retries it on a request. */
    NOT_HERE,

    /**
     * The aggregate is parked at another failure time than the retry named ([me.ahoo.wow.spi.ledger.ParkedAggregate.failedAt]):
     * the retry ran nothing and left the newer parking standing (#8996).
     */
    STALE,
}
