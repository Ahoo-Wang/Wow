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

package me.ahoo.wow.analytics.catalog.client

import org.springframework.boot.health.contributor.Health
import org.springframework.boot.health.contributor.Status

/** Wow's status between `UP` and `DOWN`, as the node's own health reports it. */
private val DEGRADED = Status("DEGRADED")

/**
 * The health of a node's subscription: `DEGRADED` with `degraded=catalog-unreachable` while polls fail and the node
 * still serves what it had, `DOWN` when it has nothing to serve, `OUT_OF_SERVICE` before the first sync.
 */
internal fun datasetCatalogHealth(subscriber: DatasetCatalogSubscriber): Health {
    val degraded = subscriber.degraded
    if (degraded != null) {
        val status = if (subscriber.servingLkg || subscriber.synced) DEGRADED else Status.DOWN
        val builder = Health.status(status)
            .withDetail("degraded", degraded)
            .withDetail("servingLkg", subscriber.servingLkg)
            .withDetail("datasets", subscriber.appliedCount)
        subscriber.lkgSavedAt?.let { builder.withDetail("savedAt", it) }
        return builder.build()
    }
    if (!subscriber.synced) {
        return Health.outOfService().withDetail("reason", "initial catalog sync pending").build()
    }
    val builder = Health.up().withDetail("datasets", subscriber.appliedCount)
    val refused = subscriber.refused
    if (refused.isNotEmpty()) {
        builder.withDetail("refused", refused.keys.map { it.toString() })
    }
    return builder.build()
}
