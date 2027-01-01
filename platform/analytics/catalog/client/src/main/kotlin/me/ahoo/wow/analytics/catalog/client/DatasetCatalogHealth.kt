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

import me.ahoo.wow.api.read.DatasetName
import org.springframework.boot.health.contributor.Health
import org.springframework.boot.health.contributor.Status

/** Wow's status between `UP` and `DOWN`, as the node's own health reports it. */
private val DEGRADED = Status("DEGRADED")

/**
 * The health of a node's subscription: `DEGRADED` with `degraded=catalog-unreachable` while polls fail and the node
 * still serves what it had, or while the catalog refuses the full feed due and the node follows what changed alone,
 * `DEGRADED` with `degraded=catalog-feed-incomplete` while the last answer, full or
 * incremental, holds a publication that names no dataset, `DEGRADED` with `degraded=lkg-persist-failed` when the last
 * LKG snapshot write failed, `DOWN` when it has nothing to serve, `OUT_OF_SERVICE` before the first sync. The refused
 * datasets are named whatever the status.
 */
internal fun datasetCatalogHealth(subscriber: DatasetCatalogSubscriber): Health {
    val degraded = subscriber.degraded
    val lkgFailure = subscriber.lkgPersistFailure
    val failedCommits = subscriber.failedCommits
    val commitFailures = subscriber.commitFailures
    if (degraded != null) {
        val status = if (subscriber.servingLkg || subscriber.synced) DEGRADED else Status.DOWN
        val builder = Health.status(status)
            .withDetail("degraded", degraded)
            .withDetail("servingLkg", subscriber.servingLkg)
            .withDetail("datasets", subscriber.appliedCount)
        subscriber.lkgSavedAt?.let { builder.withDetail("savedAt", it) }
        lkgFailure?.let { builder.withDetail("lkgPersistFailure", it) }
        appendRefused(builder, subscriber.refused)
        appendCommitFailures(builder, commitFailures, failedCommits)
        return builder.build()
    }
    if (!subscriber.synced) {
        return Health.outOfService().withDetail("reason", "initial catalog sync pending").build()
    }
    val builder = when {
        lkgFailure != null -> Health.status(DEGRADED)
            .withDetail("degraded", DatasetCatalogSubscriber.DEGRADED_LKG_PERSIST_FAILED)
            .withDetail("lkgPersistFailure", lkgFailure)
        failedCommits.isNotEmpty() -> Health.status(DEGRADED)
        else -> Health.up()
    }
    builder.withDetail("datasets", subscriber.appliedCount)
    appendRefused(builder, subscriber.refused)
    appendCommitFailures(builder, commitFailures, failedCommits)
    return builder.build()
}

/** Names the [refused] datasets; why each is, which may repeat a listener's message, is the log's to say. */
private fun appendRefused(builder: Health.Builder, refused: Map<DatasetName, String>) {
    if (refused.isNotEmpty()) {
        builder.withDetail("refused", refused.keys.map { it.toString() })
    }
}

private fun appendCommitFailures(
    builder: Health.Builder,
    commitFailures: Long,
    failedCommits: Map<DatasetName, String>,
) {
    if (commitFailures > 0 || failedCommits.isNotEmpty()) {
        builder.withDetail("commitFailures", commitFailures)
    }
    if (failedCommits.isNotEmpty()) {
        builder.withDetail("failedCommits", failedCommits.mapKeys { it.key.toString() }.toSortedMap())
    }
}
