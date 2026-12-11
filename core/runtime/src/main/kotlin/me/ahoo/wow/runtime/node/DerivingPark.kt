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

package me.ahoo.wow.runtime.node

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.kernel.HandlingRejectedException
import me.ahoo.wow.runtime.subscription.ParkedNotice
import me.ahoo.wow.runtime.subscription.ParkedNotifier
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.notifyQuietly
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import java.time.Clock

/**
 * Parks the source aggregate of an unhandled or unaccepted cross-context rejection under the saga subscription whose
 * execution derived the command, at that execution's version, instead of under `wow.receipts.<context>` (#7456).
 *
 * The deriving subscription's automatic retry then runs the deriving handler again from that version, deriving the
 * same command so the target decides it anew once its prerequisite has committed. Because the deriving subscription's
 * retry resolves its ledger entry once sending to the target's topic succeeds, another rejection of the same execution
 * re-parks it with its accumulated retry count so exponential backoff and [ParkedRetrySpec.maxRetries] still hold.
 *
 * Returns false when the deriving subscription cannot be parked here (its handler is gone, its filter no longer covers
 * the source aggregate, or its source is not one of [context]'s logs), leaving the receipt to park under
 * `wow.receipts.<context>` as [Recoverable.UNRECOVERABLE].
 */
internal class DerivingPark(
    private val context: ContextNode,
    private val options: ParkedRetryOptions,
    private val classification: FailureClassification,
    private val clock: Clock,
    private val notifier: ParkedNotifier,
) {
    private val attempts = object : LinkedHashMap<Key, Int>(REMEMBERED, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Int>?): Boolean = size > REMEMBERED
    }

    private data class Key(val subscription: SubscriptionId, val ref: AggregateRef, val version: Int)

    /**
     * Parks [rejected]'s source aggregate under its deriving saga subscription for [failure]; returns true when parked
     * (or already parked at an equal or earlier version), false when no live log saga subscription of [context] takes it.
     */
    suspend fun park(rejected: CommandReceipt.Rejected<*>, failure: HandlingRejectedException): Boolean {
        val execution = rejected.executionId
        if (execution.context != context.context) {
            return false
        }
        val source = execution.ref
        val group = context.logGroups.firstOrNull { source.type in it.types } ?: return false
        val runtime = group.subscriptions
        val targetSubscription = runtime.subscriptionNameOf(execution.subscription) ?: return false
        if (runtime.kindOf(source.type.context, targetSubscription) != FunctionKind.SAGA ||
            !runtime.covers(targetSubscription, source.type)
        ) {
            return false
        }
        val subscription = SubscriptionId(context.context, targetSubscription)
        val partition = Partitioner.partitionOf(source, group.log.partitions)
        // Wait for an active retry on this node to settle before writing, so its resolve cannot erase this park.
        runtime.awaitRetry(targetSubscription, partition, source)
        val now = clock.millis()
        val key = Key(subscription, source, execution.version)
        val retries = synchronized(attempts) { attempts[key] ?: 0 }
        val entry = ParkedAggregate(
            subscription = subscription,
            ref = source,
            partition = partition,
            fromVersion = execution.version,
            reason = classification.reasonOf(failure),
            failedAt = now,
            retries = retries,
            lastRetryAt = if (retries > 0) now else null,
            recoverable = Recoverable.UNKNOWN,
        )
        logger.warn(failure) {
            "Subscription $subscription parks $source from version ${execution.version} after a rejection from " +
                "${rejected.ref}."
        }
        if (!runtime.ledger.park(entry)) {
            return true
        }
        val stored = runtime.ledger.parked(subscription, source) ?: entry
        runtime.parkedExternally(stored)
        synchronized(attempts) { attempts[key] = retries + 1 }
        val spec = options.specOf(stored)
        when {
            retries == 0 -> notify(ParkedNotice.Kind.PARKED, runtime.shown(), stored, spec, stored.failedAt)
            spec.maxRetries > 0 && retries == spec.maxRetries -> {
                logger.warn {
                    "Subscription $subscription spent the ${spec.maxRetries} retries of $source: it waits for " +
                        "an operator."
                }
                notify(ParkedNotice.Kind.EXHAUSTED, runtime.shown(), stored, spec, now)
            }
        }
        return true
    }

    private suspend fun notify(
        kind: ParkedNotice.Kind,
        group: CheckpointGroup,
        entry: ParkedAggregate,
        spec: ParkedRetrySpec,
        at: Long,
    ) {
        if (notifier === ParkedNotifier.NONE) {
            return
        }
        notifier.notifyQuietly(ParkedNotice(kind, group, entry, spec, at))
    }

    private companion object {
        const val REMEMBERED: Int = 4_096
        private const val LOAD_FACTOR = 0.75f
        private val logger = KotlinLogging.logger {}
    }
}
