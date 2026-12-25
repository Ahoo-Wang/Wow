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

/**
 * What a subscription does as the runtime stops some of its partitions ([SubscriptionRuntime] halting them): told it
 * [stopping] once the work not started is abandoned, before the stop waits for the handlings running, so it can give
 * up what its handlers wait for that has not started either; told it [stopped] once they are stopped, so a partition
 * started here again works as before; and again as one is started, since a stop cancelled midway told it nothing.
 */
internal interface SubscriptionStops {
    fun stopping(partitions: Set<Int>)

    fun stopped(partitions: Set<Int>)
}
