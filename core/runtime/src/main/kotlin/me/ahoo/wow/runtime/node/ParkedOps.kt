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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.source.TopicSubscriptions
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.timer.TimerRunner
import me.ahoo.wow.runtime.wait.AcceptedCommands
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.Parking
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.SubscriptionId

/**
 * What an operator does with the parked entries of a node's subscriptions: list
 * and read them, retry or skip one, mark one recoverable or not (9.x `MarkRecoverable`), apply a retry spec to one
 * (9.x `ApplyRetrySpec`). The host serves it over HTTP; any node of the service answers for every entry.
 *
 * A subscription is named by its context and name ([SubscriptionId]): two contexts of one service may each have a
 * subscription of one name, such as their `wow.snapshot`, and the ledger keys an entry by both, so each one's entries
 * are its own even when the two contexts share a store, and so a ledger. An entry is the subscription's in the ledger
 * of the context (or the topic) it reads. [retry] and [skip] act at once
 * when this node owns the entry's partition, a retry only once the partition is read up to where the aggregate is
 * parked; otherwise they leave a request on the entry ([LedgerRequest]), which the owner takes on a scan of the parked
 * entries, and answer [Outcome.REQUESTED]. Marking an entry
 * and applying a spec write the ledger directly: the owner reads them on its next scan.
 */
@InternalWowApi
class ParkedOps internal constructor(private val scopes: () -> List<Scope>) {
    /** The subscriptions whose entries this node reads, in order: by context, then by name. */
    val subscriptions: List<SubscriptionId> get() = scopes().flatMapTo(sortedSetOf()) { it.ids() }.toList()

    /**
     * The subscriptions whose entries this node reads, each by the checkpoint group it runs in, ordered by group and
     * name: a subscription is one by both, since each context has its own `snapshot`.
     */
    val groupedSubscriptions: List<ParkedSubscription>
        get() = scopes()
            .flatMapTo(sortedSetOf()) { scope -> scope.ids().map { ParkedSubscription(scope.group, it.name) } }
            .toList()

    /**
     * How many entries [subscription] has parked, up to [max]: counted by the ledger ([FailureLedger.count]), which
     * reads none of them.
     */
    suspend fun count(subscription: ParkedSubscription, max: Int): Int {
        require(max >= 1) { "At least one parked entry is counted." }
        var count = 0
        for (scope in scopes().filter { it.group == subscription.group }) {
            val id = scope.ids().firstOrNull { it.name == subscription.name } ?: continue
            count += scope.ledger.count(id, max - count)
            if (count >= max) {
                break
            }
        }
        return count
    }

    /**
     * Up to [limit] entries, ordered by subscription ([SubscriptionId]) and then by aggregate as [FailureLedger.list]
     * orders them: [subscription]'s only when given, after [after] (exclusive) when given, and only [tenantId]'s when given (a
     * caller's own tenant, for one that may not act across tenants), which the ledger filters. Each subscription's
     * ledgers are read once, for at most [limit] entries each. [ParkedPage.next] is where the next page starts, null
     * when there is none.
     */
    suspend fun list(
        subscription: SubscriptionId? = null,
        after: ParkedKey? = null,
        limit: Int = DEFAULT_LIMIT,
        tenantId: String? = null,
    ): ParkedPage {
        require(limit in 1..MAX_LIMIT) { "A page holds 1 to $MAX_LIMIT entries." }
        val ids = (subscription?.let(::listOf) ?: subscriptions).filter { after == null || it >= after.subscription }
        val entries = ArrayList<ParkedView>(limit)
        for (id in ids) {
            val refAfter = after?.takeIf { it.subscription == id }?.ref
            entries += page(id, refAfter, limit - entries.size, tenantId)
            if (entries.size >= limit) {
                break
            }
        }
        val next = entries.takeIf { it.size == limit }?.last()?.let { ParkedKey(it.id, it.entry.ref) }
        return ParkedPage(entries, next)
    }

    /**
     * [subscription]'s entries after [after], [tenantId]'s only when given, at most [limit], from every ledger that
     * holds the subscription's.
     */
    private suspend fun page(
        subscription: SubscriptionId,
        after: AggregateRef?,
        limit: Int,
        tenantId: String?
    ): List<ParkedView> {
        val holders = scopes().filter { it.holds(subscription) }
        val byRef = LinkedHashMap<AggregateRef, ParkedView>()
        holders.forEach { scope ->
            scope.ledger.list(subscription, after, limit, tenantId)
                .forEach { byRef.putIfAbsent(it.ref, scope.view(it)) }
        }
        return byRef.values.sortedWith(compareBy(REF_ORDER) { it.entry.ref }).take(limit)
    }

    /** The entry parking [ref] for [subscription], if any. */
    suspend fun get(subscription: SubscriptionId, ref: AggregateRef): ParkedView? =
        locate(subscription, ref)?.let { (scope, entry) -> scope.view(entry) }

    /**
     * Handles [subscription]'s parked [ref] again from where it is parked, whatever its retry spec says: at once when
     * this node owns its partition and has read it up to there, else by a request to the owner, which a partition
     * handed off meanwhile also leaves for its next owner. With [failedAt], only the parking at that time
     * ([ParkedAggregate.failedAt], as the operator saw it): [Outcome.STALE] when the entry was parked at another.
     * Without, the current parking: a retry only handles the parked streams again.
     */
    suspend fun retry(subscription: SubscriptionId, ref: AggregateRef, failedAt: Long? = null): Outcome {
        val (scope, entry) = locate(subscription, ref) ?: return Outcome.NOT_PARKED
        if (failedAt != null && entry.failedAt != failedAt) {
            return Outcome.STALE
        }
        val runtime = scope.runner()?.takeIf { it.acts(subscription.name, ref) }
            ?: return request(scope, subscription, ref, LedgerRequest.RETRY, failedAt)
        return when (runtime.retry(subscription.name, ref, failedAt)) {
            // The partition stopped here since it was asked, or is not read up to the parked entry yet: a scan of its
            // owner retries it once it is.
            RetryOutcome.NOT_HERE -> request(scope, subscription, ref, LedgerRequest.RETRY, failedAt)
            RetryOutcome.RESOLVED -> Outcome.RESOLVED
            RetryOutcome.STALE -> Outcome.STALE
            RetryOutcome.NOT_PARKED -> Outcome.NOT_PARKED
            RetryOutcome.PARKED ->
                if (scope.ledger.parked(subscription, ref) != null) Outcome.PARKED else Outcome.NOT_PARKED
        }
    }

    /**
     * Resolves [subscription]'s parked [ref] without handling what was parked: at once when this node owns its
     * partition and no retry of it runs, else by a request to the owner, never resolved behind it: a partition handed
     * off meanwhile leaves the request for its next owner. Only the parking at [failedAt]
     * ([ParkedAggregate.failedAt], as the operator saw it), which a skip must name since it discards what was parked:
     * [Outcome.STALE] when the entry was parked at another time.
     *
     * One that throws may have taken all the same, the ledger's answer lost (#10877): what it discarded is not handled
     * then either, and asked again it answers [Outcome.NOT_PARKED], which is so.
     */
    suspend fun skip(subscription: SubscriptionId, ref: AggregateRef, failedAt: Long): Outcome {
        val (scope, entry) = locate(subscription, ref) ?: return Outcome.NOT_PARKED
        if (entry.failedAt != failedAt) {
            return Outcome.STALE
        }
        val runtime = scope.runner()?.takeIf { it.acts(subscription.name, ref) }
            ?: return request(scope, subscription, ref, LedgerRequest.SKIP, failedAt)
        if (runtime.skip(subscription.name, ref, failedAt)) {
            return Outcome.RESOLVED
        }
        // A retry of it runs, or the partition stopped here since it was asked: the owner skips it on its next scan,
        // unless a retry resolved it, or failed again, which parks it anew and clears this request, made for the
        // parking it replaces. Parked at another time since (#7412), the request is refused as stale.
        return request(scope, subscription, ref, LedgerRequest.SKIP, failedAt)
    }

    /**
     * Whether this node runs [subscription]'s partition of [ref] now: it acts on the entry at once, and publishes it.
     * False when the aggregate is not parked by it.
     */
    suspend fun owns(subscription: SubscriptionId, ref: AggregateRef): Boolean {
        val (scope, _) = locate(subscription, ref) ?: return false
        return scope.runner()?.runs(subscription.name, ref) == true
    }

    /** Zero-read ownership check for an already-listed [view], matching [locate]'s covering-scope-first order. */
    suspend fun owns(view: ParkedView): Boolean {
        val holders = scopes().filter { it.group == view.group && it.holds(view.id) }
        val scope = holders.firstOrNull { it.covers(view.id.name, view.entry.ref.type) } ?: holders.firstOrNull()
        return scope?.runner()?.runs(view.entry) == true
    }

    /**
     * Marks [subscription]'s parked [ref] [recoverable]: only the parking at [failedAt] ([ParkedAggregate.failedAt],
     * as the operator saw it), checked in the ledger's write, or whichever is there when null. Null when nothing was
     * marked: [missed] says whether the aggregate is not parked or parked at another time.
     */
    suspend fun markRecoverable(
        subscription: SubscriptionId,
        ref: AggregateRef,
        recoverable: Recoverable,
        failedAt: Long? = null,
    ): ParkedView? {
        val (scope, _) = locate(subscription, ref) ?: return null
        return ParkedAggregates(scope.ledger)
            .markRecoverable(subscription, ref, recoverable, failedAt)
            .afterOrNull
            ?.let(scope::view)
    }

    /**
     * Applies [spec] to [subscription]'s parked [ref], or its subscription's spec again when null: only to the parking
     * at [failedAt], as [markRecoverable] marks one. Null when nothing was applied ([missed]).
     */
    suspend fun applyRetrySpec(
        subscription: SubscriptionId,
        ref: AggregateRef,
        spec: ParkedRetrySpec?,
        failedAt: Long? = null,
    ): ParkedView? {
        val (scope, _) = locate(subscription, ref) ?: return null
        return ParkedAggregates(scope.ledger)
            .applyRetrySpec(subscription, ref, spec, failedAt)
            .afterOrNull
            ?.let(scope::view)
    }

    /**
     * Why an operator's change of [subscription]'s [ref] naming the parking at [failedAt] changed nothing:
     * [Outcome.STALE] when the aggregate is parked at another time, [Outcome.NOT_PARKED] when it is not parked.
     */
    suspend fun missed(subscription: SubscriptionId, ref: AggregateRef, failedAt: Long?): Outcome {
        val held = locate(subscription, ref)?.second ?: return Outcome.NOT_PARKED
        return if (failedAt != null && held.failedAt != failedAt) Outcome.STALE else Outcome.NOT_PARKED
    }

    /** Leaves [request] for the parking at [failedAt], checked in the ledger's write, or whichever is there when null. */
    private suspend fun request(
        scope: Scope,
        subscription: SubscriptionId,
        ref: AggregateRef,
        request: LedgerRequest,
        failedAt: Long?,
    ): Outcome = when (val outcome = ParkedAggregates(scope.ledger).request(subscription, ref, request, failedAt)) {
        is Parking.Changed -> Outcome.REQUESTED
        Parking.Absent -> Outcome.NOT_PARKED
        is Parking.Refused -> if (failedAt != null && outcome.held.failedAt != failedAt) {
            Outcome.STALE
        } else {
            Outcome.NOT_PARKED
        }
    }

    /**
     * The scope that holds [subscription]'s entry of [ref], with the entry: among the scopes with the subscription (each
     * log group of its context runs it), those whose filter covers [ref]'s type first.
     */
    private suspend fun locate(subscription: SubscriptionId, ref: AggregateRef): Pair<Scope, ParkedAggregate>? {
        val holders = scopes().filter { it.holds(subscription) }
        val (covering, others) = holders.partition { it.covers(subscription.name, ref.type) }
        for (scope in covering + others) {
            scope.ledger.parked(subscription, ref)?.let { return scope to it }
        }
        return null
    }

    /** What [retry] or [skip] came to. */
    @InternalWowApi
    enum class Outcome {
        /** Handled (or skipped) here: the entry is resolved. */
        RESOLVED,

        /** Retried here and failed again: the entry stays parked, from where it failed. */
        PARKED,

        /**
         * Left for the owner of the entry's partition, which runs it on its next scan; a retry, once the partition is
         * read up to where the aggregate is parked.
         */
        REQUESTED,

        /** The aggregate is not parked by the subscription. */
        NOT_PARKED,

        /**
         * Refused: the entry was parked at another time than the action named, resolved and parked again since, so
         * acting on it would act on a failure nobody looked at.
         */
        STALE,
    }

    /**
     * What acts on a scope's entries on this node: whether it [runs] an entry's partition, and so publishes the entry;
     * whether it [acts] on one at once rather than leaving a request to the owner; and how it
     * [retry]s or [skip]s one, true when the entry is resolved.
     */
    internal interface Runner {
        suspend fun runs(subscription: String, ref: AggregateRef): Boolean

        suspend fun runs(entry: ParkedAggregate): Boolean = runs(entry.subscription.name, entry.ref)

        suspend fun acts(subscription: String, ref: AggregateRef): Boolean = runs(subscription, ref)

        suspend fun retry(subscription: String, ref: AggregateRef, failedAt: Long? = null): RetryOutcome

        suspend fun skip(subscription: String, ref: AggregateRef, failedAt: Long): Boolean
    }

    /**
     * Where a node's subscriptions keep their entries: the [ledger] of the subscriptions [ids] lists, by their contexts
     * and names, retried by [options], acted on by [runner] when this node has one, [covers] telling whether a
     * subscription takes a type.
     */
    internal class Scope(
        val group: CheckpointGroup,
        val ids: () -> Set<SubscriptionId>,
        val ledger: FailureLedger,
        val options: ParkedRetryOptions,
        val runner: () -> Runner?,
        val covers: (String, AggregateType) -> Boolean,
    ) {
        /** Whether the scope holds [subscription]'s entries: it runs that subscription of that context. */
        fun holds(subscription: SubscriptionId): Boolean = subscription in ids()

        /** [entry] as an operator sees it: its subscription's context and spec are the entry's own subscription's. */
        fun view(entry: ParkedAggregate): ParkedView = ParkedView(entry, options.specOf(entry), group)

        companion object {
            fun of(runtime: SubscriptionRuntime): Scope = Scope(
                runtime.shown(),
                { runtime.subscriptionIds },
                runtime.ledger,
                runtime.options.parked,
                { runnerOf(runtime) },
                runtime::covers,
            )

            /**
             * The parked timers of a context's log [group] sent by its [timers] over a log of [partitions] partitions,
             * each entry a target whose timers are parked ([TimerRunner.parkedSubscription]).
             * Nothing retries them automatically: they wait for an operator. Retrying or skipping changes the timers
             * in their store, so any node acts at once; the node that runs the target's partition of the group
             * publishes the entry.
             */
            fun of(group: CheckpointGroup, timers: TimerRunner, partitions: Int): Scope {
                val ids = setOf(timers.parkedSubscription)
                val runner = object : Runner {
                    override suspend fun runs(subscription: String, ref: AggregateRef): Boolean =
                        Partitioner.partitionOf(ref, partitions) in timers.partitions

                    override suspend fun acts(subscription: String, ref: AggregateRef): Boolean = true

                    override suspend fun retry(
                        subscription: String,
                        ref: AggregateRef,
                        failedAt: Long?,
                    ): RetryOutcome = if (timers.retry(ref, failedAt) != null) {
                        RetryOutcome.RESOLVED
                    } else {
                        val held = timers.ledger.parked(timers.parkedSubscription, ref)
                        if (held != null && failedAt != null && held.failedAt != failedAt) {
                            RetryOutcome.STALE
                        } else {
                            RetryOutcome.NOT_PARKED
                        }
                    }

                    override suspend fun skip(subscription: String, ref: AggregateRef, failedAt: Long): Boolean =
                        timers.skip(ref, failedAt) != null
                }
                return Scope(
                    group,
                    { ids },
                    timers.ledger,
                    ParkedRetryOptions(spec = ParkedRetrySpec(maxRetries = 0)),
                    { runner },
                    { _, _ -> true },
                )
            }

            /**
             * The aggregates [skips] parked in the log [group]'s ledger, those of its types the context's access walks
             * or snapshot rewrites could not read ([MaintenanceSkips]). Nothing retries them automatically: they wait
             * for an operator. A retry runs the work on the aggregate again ([retry], true when its entry resolved),
             * a skip resolves the entry and leaves undone what the work could not do; any node acts at once, and the
             * node that runs the aggregate's partition of the group publishes the entry.
             */
            fun of(
                group: LogGroupNode,
                skips: MaintenanceSkips,
                retry: suspend (AggregateRef, Long?) -> RetryOutcome,
            ): Scope {
                val ids = setOf(skips.subscription)
                val runtime = group.subscriptions
                val runner = object : Runner {
                    override suspend fun runs(subscription: String, ref: AggregateRef): Boolean =
                        Partitioner.partitionOf(ref, group.log.partitions) in runtime.partitions

                    override suspend fun acts(subscription: String, ref: AggregateRef): Boolean = true

                    override suspend fun retry(
                        subscription: String,
                        ref: AggregateRef,
                        failedAt: Long?,
                    ): RetryOutcome = retry(ref, failedAt)

                    override suspend fun skip(subscription: String, ref: AggregateRef, failedAt: Long): Boolean =
                        skips.skip(ref, failedAt)
                }
                return Scope(
                    runtime.group,
                    { ids },
                    runtime.ledger,
                    ParkedRetryOptions(spec = ParkedRetrySpec(maxRetries = 0)),
                    { runner },
                    { _, type -> type in group.types },
                )
            }

            /**
             * Detached commands answered at `accepted` that still failed and were parked as `skipOnly` in [group]'s
             * ledger ([AcceptedCommands]). No worker retries them: `retry` leaves them parked without queuing a
             * request, and `skip` resolves them on any node; the owner of the aggregate's partition publishes them.
             */
            fun of(group: LogGroupNode, accepted: AcceptedCommands): Scope {
                val ids = setOf(accepted.subscription)
                val runtime = group.subscriptions
                val runner = object : Runner {
                    override suspend fun runs(subscription: String, ref: AggregateRef): Boolean =
                        Partitioner.partitionOf(ref, group.log.partitions) in runtime.partitions

                    override suspend fun acts(subscription: String, ref: AggregateRef): Boolean = true

                    override suspend fun retry(
                        subscription: String,
                        ref: AggregateRef,
                        failedAt: Long?,
                    ): RetryOutcome = RetryOutcome.PARKED

                    override suspend fun skip(subscription: String, ref: AggregateRef, failedAt: Long): Boolean =
                        accepted.skip(ref, failedAt)
                }
                return Scope(
                    runtime.group,
                    { ids },
                    runtime.ledger,
                    ParkedRetryOptions(spec = ParkedRetrySpec(maxRetries = 0)),
                    { runner },
                    { _, type -> type in group.types },
                )
            }

            private fun runnerOf(runtime: SubscriptionRuntime): Runner = object : Runner {
                override suspend fun runs(subscription: String, ref: AggregateRef): Boolean =
                    runtime.runsPartitionOf(subscription, ref)

                override suspend fun runs(entry: ParkedAggregate): Boolean = runtime.runsPartitionOf(entry)

                override suspend fun retry(subscription: String, ref: AggregateRef, failedAt: Long?): RetryOutcome =
                    runtime.retry(subscription, ref, failedAt)

                override suspend fun skip(subscription: String, ref: AggregateRef, failedAt: Long): Boolean =
                    runtime.skip(subscription, ref, failedAt)
            }

            /**
             * The entries of [topic]'s subscriptions, in the group they run in now ([TopicSubscriptions.runtimeGroup]),
             * that of the incarnation its runtime reads: a node builds its scopes each time it is asked, so the group
             * follows a join of another incarnation.
             */
            fun of(topic: TopicSubscriptions, options: ParkedRetryOptions): Scope {
                val ids = topic.subscriptions.mapTo(HashSet()) { it.id }
                return Scope(
                    topic.runtimeGroup,
                    { ids },
                    topic.ledger,
                    options,
                    { topic.runtime?.let(::runnerOf) },
                    { name, type -> topic.subscriptions.any { it.name == name && it.filter.context == type.context } },
                )
            }
        }
    }

    @InternalWowApi
    companion object {
        const val DEFAULT_LIMIT: Int = 100
        const val MAX_LIMIT: Int = 1_000

        /**
         * The entries of [runtimes]' subscriptions, and the parked timers of [timers], each runner with the runtime of
         * its log group and the partitions of the group's log, for a host that runs them without a [ServiceNode].
         */
        @JvmStatic
        @JvmOverloads
        fun of(
            runtimes: Collection<SubscriptionRuntime>,
            timers: Map<TimerRunner, Pair<SubscriptionRuntime, Int>> = emptyMap(),
        ): ParkedOps {
            val scopes = runtimes.map { Scope.of(it) } +
                timers.map { (runner, group) -> Scope.of(group.first.group, runner, group.second) }
            return ParkedOps { scopes }
        }

        /** The ledger's aggregate order (context, aggregate name, tenant, id), each compared by code point. */
        private val REF_ORDER: Comparator<AggregateRef> = Comparator { left, right ->
            sequenceOf(
                left.type.context to right.type.context,
                left.type.name to right.type.name,
                left.tenantId to right.tenantId,
                left.id to right.id,
            ).map { (one, other) -> byCodePoint(one, other) }.firstOrNull { it != 0 } ?: 0
        }

        private fun byCodePoint(left: String, right: String): Int {
            val one = left.codePoints().iterator()
            val other = right.codePoints().iterator()
            while (one.hasNext() && other.hasNext()) {
                val compared = one.nextInt().compareTo(other.nextInt())
                if (compared != 0) {
                    return compared
                }
            }
            return one.hasNext().compareTo(other.hasNext())
        }
    }
}

/** A subscription whose entries park, by the checkpoint [group] it runs in and its [name]. */
@InternalWowApi
data class ParkedSubscription(val group: CheckpointGroup, val name: String) : Comparable<ParkedSubscription> {
    override fun compareTo(other: ParkedSubscription): Int =
        GROUP_ORDER.compare(group, other.group).takeIf { it != 0 } ?: name.compareTo(other.name)
}

/** The order of checkpoint groups an operator reads them in: by service, then name, then incarnation. */
internal val GROUP_ORDER: Comparator<CheckpointGroup> =
    compareBy<CheckpointGroup>({ it.group.service }, { it.group.name }, { it.incarnation })

/** Where a listing of parked entries stands: an entry of [subscription] parking [ref]. */
@InternalWowApi
data class ParkedKey(val subscription: SubscriptionId, val ref: AggregateRef)

/** One page of [ParkedOps.list]: its [entries], and the key the [next] page starts after (null at the end). */
@InternalWowApi
data class ParkedPage(val entries: List<ParkedView>, val next: ParkedKey?)

/**
 * A parked [entry] as an operator sees it, with the [spec] it is retried by and the checkpoint [group] it runs in: its
 * service, its name and the incarnation of the topic it reads.
 */
@InternalWowApi
data class ParkedView(val entry: ParkedAggregate, val spec: ParkedRetrySpec, val group: CheckpointGroup) {
    /** The subscription that parked the entry. */
    val id: SubscriptionId get() = entry.subscription

    /** The context the entry's subscription belongs to, whose command topic takes the entry's ledger commands. */
    val context: String get() = entry.subscription.context

    /** When the next automatic retry is due (epoch milliseconds), null when there is none. */
    val nextRetryAt: Long? get() = entry.nextRetryAt(spec)

    val status: Status
        get() = when {
            entry.skipOnly || entry.recoverable == Recoverable.UNRECOVERABLE -> Status.UNRECOVERABLE
            entry.exhausted(spec) -> Status.EXHAUSTED
            else -> Status.SCHEDULED
        }

    /** Whether an entry is retried automatically. */
    @InternalWowApi
    enum class Status {
        /** Retried automatically, at [nextRetryAt]. */
        SCHEDULED,

        /** Its spec's retries are spent (9.x: not retryable): it waits for an operator. */
        EXHAUSTED,

        /**
         * Not retried automatically: an operator marked it so, or it is `skipOnly` (its source no longer holds what it
         * is parked from, or it records failed detached `accepted` commands under `wow.commands.accepted`), so it can
         * only be skipped.
         */
        UNRECOVERABLE,
    }
}
