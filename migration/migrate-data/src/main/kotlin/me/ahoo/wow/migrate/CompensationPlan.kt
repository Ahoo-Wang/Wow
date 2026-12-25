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
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.restated
import me.ahoo.wow.spi.subscription.SubscriptionId

/**
 * The 9.x executions this map imports as parked entries of V10 subscriptions (.4):
 * [mappings] resolved against the [manifest] and the imported [aggregates], less what [exclusionOf] and [keepsNul] refuse.
 *
 * The 9.x compensation service may hold the failures of several services. This run takes those of the 9.x contexts
 * it migrates ([covers]): the contexts of its aggregates and of its subscription mappings. The others are another
 * run's.
 */
internal class CompensationPlan(
    val mappings: List<SubscriptionMapping>,
    private val manifest: Manifest,
    internal val aggregates: Map<NineXAggregate, AggregatePlan>,
    internal val keepsNul: Boolean,
    private val exclusionOf: (NineXAggregate, String) -> Exclusion?,
    internal val service: String = "",
) {
    /** The mapping of each 9.x processor. */
    val processors: Map<NineXProcessor, SubscriptionMapping> = mappings.associateBy { it.source() }

    /** The 9.x contexts whose executions this run imports. */
    val contexts: Set<String> = (aggregates.keys.map { it.context } + processors.keys.map { it.context }).toSortedSet()

    /** Whether this run imports the executions of [function]: it is of a 9.x context the run migrates. */
    fun covers(function: NineXFunction): Boolean = function.context in contexts

    /** The V10 subscription [function]'s executions are parked for; null when its processor is not mapped. */
    fun subscriptionOf(function: NineXFunction): String? = processors[function.owner]?.subscriptionOf(function.name)

    /**
     * Every subscription of the Manifest, by its context and name, where the import may have parked an execution: a
     * mapping names its subscriptions only by the functions of the executions it meets.
     */
    val subscriptions = manifest.contexts.flatMap { ctx -> ctx.subscriptions.map { SubscriptionId(ctx.name, it.name) } }

    /** Whether a context of the Manifest declares a V10 subscription named [name]. */
    fun declares(name: String): Boolean = declarationsOf(name).isNotEmpty()

    /** Each context declaring a V10 subscription named [name], with its declaration, in the Manifest's order. */
    private fun declarationsOf(name: String): List<Pair<ContextManifest, SubscriptionManifest>> =
        manifest.contexts.flatMap { context -> context.subscriptions.filter { it.name == name }.map { context to it } }

    /**
     * Why [subscription]'s executions on events of [aggregate] cannot be parked in V10; null when they can: the
     * subscription is in the Manifest, the aggregate's streams are imported by this map, and the subscription reads
     * them from its own context's log, where a parked entry is resumed by version. A subscription of another
     * context's published events parks by topic offset, which a 9.x execution has none of.
     *
     * Contexts may declare subscriptions of one name: the one that parks the aggregate is its V10 context's, so it is
     * looked up there, whatever the order of the Manifest; another context's is named only when that one has none.
     */
    fun problemOf(subscription: String, aggregate: NineXAggregate): String? {
        val declared = declarationsOf(subscription)
        if (declared.isEmpty()) {
            return "the V10 subscription $subscription is not in the Manifest"
        }
        val plan = aggregates[aggregate] ?: return "this map does not import the 9.x aggregate $aggregate"
        val target = plan.target
        val (context, manifest) = declared.firstOrNull { (context, _) -> context.name == target.context } ?: declared.first()
        val source = manifest.source
        return when {
            manifest.isReceiptHandler || manifest.job != null ->
                "the V10 subscription $subscription does not read events"

            (source.context ?: context.name) != context.name || context.name != target.context ->
                "the V10 subscription $subscription of ${context.name} does not read the log of ${target.context}"

            source.aggregates.isNotEmpty() && target.name !in source.aggregates ->
                "the V10 subscription $subscription does not read $target"

            else -> null
        }
    }

    /**
     * The V10 parked entry of the unresolved 9.x [execution], in the log partition [partitionOf] gives its
     * aggregate, or why there is none: the map excludes the instance it failed on, among others.
     */
    suspend fun parkedOf(execution: NineXExecutionFailed, partitionOf: suspend (AggregateRef) -> Int): ParkedTarget {
        val subscription = subscriptionOf(execution.function)
            ?: return ParkedTarget.Unresolved("the 9.x processor ${execution.function.owner} has no subscription mapping")
        problemOf(subscription, execution.aggregate)?.let { return ParkedTarget.Unresolved(it) }
        exclusionOf(execution.aggregate, execution.aggregateId.id)
            ?.let { return ParkedTarget.Unresolved("its instance, the ${it.subject()}, is excluded: ${it.reason}") }
        unstorableReason(execution)?.let { return ParkedTarget.Unresolved(it) }
        val target = aggregates.getValue(execution.aggregate).target
        val ref = execution.held { target.ref(execution.aggregateId.tenantId, execution.aggregateId.id) }
        return ParkedTarget.Parked(
            execution.parkedAs(SubscriptionId(target.context, subscription), ref, partitionOf(ref)),
        )
    }

    /** A restate operation bringing an imported entry up to its 9.x execution's current retry state. */
    internal data class Restate(
        val revision: Long,
        val reason: String,
        val failedAt: Long,
        val retries: Int,
        val lastRetryAt: Long?,
        val retrySpec: ParkedRetrySpec?,
        val recoverable: Recoverable,
        val parking: Long,
    )

    /**
     * The restate that brings [parked], the entry parking [target]'s aggregate for its subscription, up to [target],
     * the entry the 9.x [execution] parks now ([parkedOf]): why it is parked and its retry state, as 9.x went on
     * retrying the execution after the import parked it. Null when [parked] is not the import's entry of [execution]
     * (another execution's, or one V10 parked or re-parked itself, whose reason has no such mark), or already says
     * what [target] says. Keeps a failure time advanced by one millisecond to break a tie with a replaced parking
     * (#8988), so fences naming the replaced parking still reject (#9422). Applied at the revision read, so it covers
     * no write made since.
     */
    fun restateOf(
        parked: ParkedAggregate,
        target: ParkedAggregate,
        execution: NineXExecutionFailed,
    ): Restate? {
        if (originOf(parked.reason) != execution.id) {
            return null
        }
        val failedAt = if (parked.failedAt == target.failedAt + 1) parked.failedAt else target.failedAt
        val restate = Restate(
            revision = parked.revision,
            reason = target.reason,
            failedAt = failedAt,
            retries = target.retries,
            lastRetryAt = target.lastRetryAt,
            retrySpec = target.retrySpec,
            recoverable = target.recoverable,
            parking = parked.failedAt,
        )
        val restated = parked.restated(
            restate.reason,
            restate.failedAt,
            restate.retries,
            restate.lastRetryAt,
            restate.retrySpec,
            restate.recoverable,
        )
        return restate.takeUnless {
            restated.copyWith(nextAttemptAt = parked.nextAttemptAt, revision = parked.revision) == parked
        }
    }

    /**
     * Whether [entry], which the import parked for the 9.x [execution] (its [originOf]), still stands for it: the
     * execution is still unresolved in 9.x, of a context this run migrates, and still parks that aggregate for that
     * subscription from that version. Null [execution]: 9.x no longer has it.
     */
    suspend fun stillParks(entry: ParkedAggregate, execution: NineXExecutionFailed?): Boolean {
        if (execution == null || !execution.unresolved || !covers(execution.function)) {
            return false
        }
        val target = (parkedOf(execution) { entry.partition } as? ParkedTarget.Parked)?.entry ?: return false
        return target.subscription == entry.subscription && target.ref == entry.ref &&
            target.fromVersion == entry.fromVersion
    }

    companion object {
        private const val ORIGIN_START = " [9.x execution "
        private const val ORIGIN_END = "]"

        /**
         * The reason of [execution]'s parked entry: `<error code>: [9.x execution <id>]`. A reason names what failed,
         * never a value it failed on, as V10's do (`FailureReasons`): the 9.x message and stack trace stay behind, in
         * the 9.x execution the mark names. The ops console groups the entries by the part before the colon, as it
         * groups V10's by their class.
         *
         * The trailing mark names the execution the import parked the entry for ([originOf]): a later
         * import resolves the entry once 9.x no longer leaves the execution unresolved, and `compare` reports it until
         * then. An entry V10 parks itself, or re-parks after a failed resume, has a reason of its own and is never
         * touched.
         */
        fun reasonOf(execution: NineXExecutionFailed): String =
            "${execution.errorCode}:$ORIGIN_START${execution.id}$ORIGIN_END"

        /** The id of the 9.x execution the import parked an entry of [reason] for; null for any other entry. */
        fun originOf(reason: String): String? {
            val start = reason.lastIndexOf(ORIGIN_START)
            if (!reason.endsWith(ORIGIN_END) || start < 0) {
                return null
            }
            return reason.substring(start + ORIGIN_START.length, reason.length - ORIGIN_END.length)
                .takeIf { it.isNotBlank() && ' ' !in it }
        }

        /** The V10 mark of the 9.x `RecoverableType` [name] (9.x `MarkRecoverable`); an unknown name is [Recoverable.UNKNOWN]. */
        fun recoverableOf(name: String): Recoverable =
            Recoverable.entries.firstOrNull { it.name == name } ?: Recoverable.UNKNOWN
    }
}

/** The V10 parked entry of a 9.x execution, or why it has none. */
internal sealed interface ParkedTarget {
    data class Parked(val entry: ParkedAggregate) : ParkedTarget

    /** Not imported, for [reason]. */
    data class Unresolved(val reason: String) : ParkedTarget
}
