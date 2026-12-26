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

package me.ahoo.wow.runtime.cluster

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Cluster timings short enough for tests, keeping the ratios of the defaults. */
fun fastOptions(
    forwardTimeout: Duration? = 1.seconds,
    maxInFlightPerNode: Int = 1_024,
    drainTimeout: Duration = 5.seconds,
    leaseParallelism: Int = ClusterOptions().leaseParallelism,
    reconcileTimeout: Duration = ClusterOptions().reconcileTimeout,
): ClusterOptions = ClusterOptions(
    leaseTtl = 1_500.milliseconds,
    renewInterval = 300.milliseconds,
    memberTtl = 1_500.milliseconds,
    heartbeatInterval = 300.milliseconds,
    reconcileInterval = 100.milliseconds,
    routeRefreshInterval = 100.milliseconds,
    forwardTimeout = forwardTimeout,
    maxInFlightPerNode = maxInFlightPerNode,
    drainTimeout = drainTimeout,
    leaseParallelism = leaseParallelism,
    reconcileTimeout = reconcileTimeout,
)
