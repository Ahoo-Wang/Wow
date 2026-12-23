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

package me.ahoo.wow.migrate

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.SubscriptionId
import kotlin.time.Duration.Companion.seconds

/*
 * What V10's failure ledger holds of a 9.x execution. Its types refuse what 9.x stored without a check, a negative
 * number of retries say (9.x before v8.9.8): every use of them goes through [held], so that such a one fails by its name.
 */

/** What [build] makes of this execution's values, or a failure that names it when a V10 type refuses one. */
internal inline fun <T> NineXExecutionFailed.held(build: () -> T): T = try {
    build()
} catch (refused: IllegalArgumentException) {
    throw MigrationException(
        "9.x execution $id holds what V10 cannot park: ${refused.message} Correct it in the 9.x store, or retry or " +
            "skip it in 9.x.",
    )
}

/** The entry that parks [ref], in its log's [partition], for [subscription]. */
internal fun NineXExecutionFailed.parkedAs(
    subscription: SubscriptionId,
    ref: AggregateRef,
    partition: Int,
): ParkedAggregate = held {
    ParkedAggregate.of(
        subscription = subscription,
        ref = ref,
        partition = partition,
        fromVersion = version,
        reason = CompensationPlan.reasonOf(this),
        failedAt = executeAt,
        retries = retries,
        // 9.x starts the retry state at the failure; V10 counts from the failure until the first retry started.
        lastRetryAt = retryAt.takeIf { retries > 0 },
        retrySpec = specOf(this),
        recoverable = CompensationPlan.recoverableOf(recoverable),
    )
}

/** Its retry spec. */
internal fun NineXExecutionFailed.parkedSpec(): ParkedRetrySpec = held { specOf(this) }

/** [parkedSpec], null when V10 refuses it. */
internal fun NineXExecutionFailed.parkedSpecOrNull(): ParkedRetrySpec? = try {
    specOf(this)
} catch (_: IllegalArgumentException) {
    null
}

private fun specOf(execution: NineXExecutionFailed): ParkedRetrySpec =
    ParkedRetrySpec.of(execution.maxRetries, execution.minBackoff.seconds, execution.executionTimeout.seconds)
