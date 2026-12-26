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

import me.ahoo.wow.kernel.AttemptWatch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Options short enough for tests. The handler's timeout is the runtime's default, as a node runs with it, so every
 * attempt goes through its worker's watch ([AttemptWatch]).
 */
fun testOptions(
    maxInFlight: Int = 1_024,
    maxAttempts: Int = 3,
    checkpointInterval: Duration = 10.milliseconds,
    stopTimeout: Duration = 2.seconds,
): SubscriptionOptions = SubscriptionOptions(
    maxInFlight = maxInFlight,
    retry = RetryPolicy(
        maxAttempts = maxAttempts,
        initialBackoff = 1.milliseconds,
        maxBackoff = 5.milliseconds,
        timeout = SubscriptionOptions().retry.timeout,
        maxInPlace = SubscriptionOptions().retry.maxInPlace,
    ),
    checkpointInterval = checkpointInterval,
    stopTimeout = stopTimeout,
    readRetry = RetryPolicy(maxAttempts = 1, initialBackoff = 1.milliseconds, maxBackoff = 5.milliseconds),
)
