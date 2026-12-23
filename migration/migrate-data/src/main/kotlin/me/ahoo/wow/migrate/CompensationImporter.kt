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
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAmendment
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.amended
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.SubscriptionId
import kotlin.time.Duration.Companion.seconds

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
    private val aggregates: Map<NineXAggregate, AggregatePlan>,
    private val keepsNul: Boolean,
    private val exclusionOf: (NineXAggregate, String) -> Exclusion?,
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
        if (!keepsNul) execution.holdingNul()?.let { return ParkedTarget.Unresolved(it) }
        val target = aggregates.getValue(execution.aggregate).target
        val ref = held(execution) { target.ref(execution.aggregateId.tenantId, execution.aggregateId.id) }
        val parking = SubscriptionId(target.context, subscription)
        val partition = partitionOf(ref)
        return ParkedTarget.Parked(held(execution) { entryOf(execution, parking, ref, partition) })
    }

    /** What [build] makes of [execution]; what V10's types refuse, a negative number say, fails by its name. */
    private inline fun <T> held(execution: NineXExecutionFailed, build: () -> T): T = try {
        build()
    } catch (refused: IllegalArgumentException) {
        throw MigrationException(
            "9.x execution ${execution.id} holds what V10 cannot park: ${refused.message} Correct it in the 9.x store, " +
                "or retry or skip it in 9.x.",
        )
    }

    private fun entryOf(execution: NineXExecutionFailed, subscription: SubscriptionId, ref: AggregateRef, partition: Int) =
        ParkedAggregate.of(
            subscription = subscription,
            ref = ref,
            partition = partition,
            fromVersion = execution.version,
            reason = reasonOf(execution),
            failedAt = execution.executeAt,
            retries = execution.retries,
            // 9.x starts the retry state at the failure; V10 counts from the failure until the first retry started.
            lastRetryAt = execution.retryAt.takeIf { execution.retries > 0 },
            retrySpec = ParkedRetrySpec.of(
                execution.maxRetries,
                execution.minBackoff.seconds,
                execution.executionTimeout.seconds,
            ),
            recoverable = recoverableOf(execution.recoverable),
        )

    /**
     * The restate that brings [parked], the entry parking [target]'s aggregate for its subscription, up to [target],
     * the entry the 9.x [execution] parks now ([parkedOf]): why it is parked and its retry state, as 9.x went on
     * retrying the execution after the import parked it. Null when [parked] is not the import's entry of [execution]
     * (another execution's, or one V10 parked or re-parked itself, whose reason has no such mark), or already says
     * what [target] says. Keeps a failure time [FailureLedger.park] advanced by one millisecond to break a tie with a
     * replaced parking (#8988), so fences naming the replaced parking still reject (#9422). Applied at the revision
     * read, so it covers no write made since.
     */
    fun restateOf(
        parked: ParkedAggregate,
        target: ParkedAggregate,
        execution: NineXExecutionFailed
    ): ParkedAmendment.Restate? {
        if (originOf(parked.reason) != execution.id) {
            return null
        }
        val failedAt = if (parked.failedAt == target.failedAt + 1) parked.failedAt else target.failedAt
        val restate = ParkedAmendment.Restate(
            revision = parked.revision,
            reason = target.reason,
            failedAt = failedAt,
            retries = target.retries,
            lastRetryAt = target.lastRetryAt,
            retrySpec = target.retrySpec,
            recoverable = target.recoverable,
            parking = parked.failedAt,
        )
        val restated = checkNotNull(parked.amended(restate))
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

/**
 * The import of the 9.x executions since it started: those [imported] as parked entries, those [already] parked in
 * V10, and the [unresolved] ones not imported; [others] are of the 9.x contexts another run migrates. Of those already
 * parked, [restated] were the import's own entries brought up to the execution's state in 9.x.
 */
internal data class CompensationProgress(
    val imported: Long,
    val already: Long,
    val unresolved: Long,
    val others: Long,
    val done: Boolean,
    val resolved: Long = 0,
    val restated: Long = 0,
) {
    fun render(): String =
        "9.x compensation${if (done) " done" else ""}: ${imported + already + unresolved} unresolved executions, " +
            "$imported imported, $already already parked, $unresolved not imported; $others of other services left" +
            (if (resolved > 0) "; $resolved imported entries resolved, 9.x no longer leaving them unresolved" else "") +
            if (restated > 0) "; $restated imported entries restated to their executions' retry state in 9.x" else ""
}

/**
 * Imports the unresolved executions of the 9.x compensation service as parked entries of the V10 service's failure
 * ledger, after the event streams, so a failure 9.x still retries is not lost at the
 * cut-over: the V10 service retries it automatically and the ops service lists it.
 *
 * - **Unresolved only.** A succeeded execution, or one whose 9.x aggregate was deleted (skipped), is history and is
 *   not read; `FAILED` and `PREPARED` ones are imported.
 * - **One entry per execution.** The 9.x processor function's mapped subscription ([CompensationPlan.parkedOf]) parks
 *   the failed event's V10 aggregate from its version, with the 9.x retries, retry spec, recoverable mark and error
 *   code; never the message or the stack trace, which may hold a value the failure was about and which the 9.x
 *   execution its reason names keeps. An execution whose processor is not mapped, whose
 *   aggregate's streams are not imported, or whose version the log does not hold is reported `UNRESOLVED` and not
 *   imported.
 * - **Idempotent.** An aggregate the subscription already parks from that version or an earlier one is left as it
 *   is: V10 parks the aggregate from its earliest failure, and its resume handles the later ones. One exception: the
 *   entry the import parked for this very execution is restated to what 9.x holds of it now
 *   ([CompensationPlan.restateOf]), its reason, failure time and retry state, as 9.x retries it until the cut-over;
 *   a run again over the same 9.x state writes nothing.
 * - **Convergent**. 9.x keeps retrying while the migration runs, so an execution an early import
 *   parked may succeed, or be skipped, before the cut-over. Each entry the import parks names its execution in its
 *   reason ([CompensationPlan.reasonOf]); a walk that starts from the first execution (the first one, or the final
 *   `--restart`) first resolves every such entry whose execution 9.x no longer leaves unresolved
 *   ([CompensationPlan.stillParks]), then parks the executions still unresolved, so an aggregate that another,
 *   later execution still holds is parked again from that one's version. An entry without the mark, which V10 parked
 *   itself, is never touched.
 * - **Checkpointed.** Executions are walked in id order, a page of [ImportOptions.pageSize] at a time, and the
 *   checkpoint ([CompensationCheckpoint]) moves after each page; [ImportOptions.restart] walks every one again. A dry
 *   run reads and resolves every execution and writes nothing; it does not look in the log, which it left empty.
 */
internal class CompensationImporter(
    private val source: NineXCompensationSource,
    private val plan: MigrationPlan,
    private val logOf: suspend (String) -> EventLog,
    private val ledger: suspend () -> FailureLedger,
    private val checkpoints: CheckpointRepository,
    private val options: ImportOptions = ImportOptions(),
    private val progress: (CompensationProgress) -> Unit = {},
    private val report: (String) -> Unit = {},
    private val running: () -> Boolean = { true },
    private val partitionsOf: suspend (String) -> Int = { logOf(it).partitions },
) {
    /** Imports the unresolved executions not yet imported, and marks the import complete. */
    suspend fun importAll(): CompensationProgress {
        // A dry run of the streams records no checkpoint: it reads the executions whatever the streams' import stands at.
        val pending = plan.aggregates.keys.filter { checkpoints.load().of(it)?.completed != true }
        if (!options.dryRun && pending.isNotEmpty()) {
            throw MigrationException(
                "The full import of $pending has not completed: import the streams before the 9.x compensation.",
            )
        }
        var checkpoint = checkpoints.load().compensation?.takeUnless { options.restart } ?: CompensationCheckpoint()
        if (!options.dryRun && !checkpoint.completed && !options.overwriteCompensation) {
            protectTargetMarks()
        }
        if (!options.dryRun && checkpoint.after == null && !checkpoint.completed) {
            // Saved first: a run stopped while it converges walks from the first execution again, and so parks again
            // what another execution still holds of an aggregate whose entry it resolved.
            checkpoints.update { it.with(checkpoint) }
            checkpoint = checkpoint.copy(resolved = converge())
        }
        while (!checkpoint.completed) {
            val page = blocking { source.unresolved(checkpoint.after, options.pageSize) }
            checkpoint = if (page.isEmpty()) {
                checkpoint.copy(completed = true)
            } else {
                page.fold(checkpoint.copy(after = page.last().id)) { counted, execution ->
                    counted.counting(import(execution))
                }
            }
            checkpoints.update { it.with(checkpoint) }
            if (!checkpoint.completed) {
                progress(checkpoint.progress())
                stopIfAsked(running) {
                    "the 9.x compensation imported up to the execution ${checkpoint.after}, " +
                        importResumes(options.dryRun, options.restart)
                }
            }
        }
        return checkpoint.progress().also(progress)
    }

    /**
     * Checks that the target V10 failure ledger does not already hold V10 activity or operator marks (#8912) before
     * any converge or restate runs: refuses by default unless [ImportOptions.overwriteCompensation] is set.
     */
    private suspend fun protectTargetMarks() {
        val ledger = ledger()
        val findings = ArrayList<String>()
        for (subscription in plan.compensation.subscriptions) {
            var after: AggregateRef? = null
            do {
                val page = ledger.list(subscription, after, options.pageSize)
                for (entry in page) {
                    protectedReasonOf(entry)?.let { reason ->
                        findings += "${entry.subscription.name} ${entry.ref}: $reason"
                    }
                }
                after = page.lastOrNull()?.ref
            } while (page.size == options.pageSize)
        }
        if (findings.isNotEmpty()) {
            val preview = findings.take(MAX_PROTECTED_REPORTED).joinToString("; ")
            val more = if (findings.size > MAX_PROTECTED_REPORTED) {
                "; and ${findings.size - MAX_PROTECTED_REPORTED} more"
            } else {
                ""
            }
            throw MigrationException(
                "Refusing to overwrite V10 failure ledger marks: the target ledger already holds V10 activity or " +
                    "operator marks ($preview$more). Run import --final before enabling V10, or pass " +
                    "${MigrateData.OVERWRITE_COMPENSATION} to overwrite imported compensation entries anyway.",
            )
        }
    }

    /**
     * Why [entry] in the target V10 failure ledger must not be overwritten by default; null when it is an unmodified
     * entry imported from 9.x (or one whose 9.x execution advanced during the dual run before V10 was enabled).
     */
    private suspend fun protectedReasonOf(entry: ParkedAggregate): String? {
        val request = entry.request?.name ?: entry.unknownRequest
        if (request != null) {
            return "carries an operator request ($request)"
        }
        if (entry.nextAttemptAt != null) {
            return "is already scheduled by a running V10 node"
        }
        val origin = CompensationPlan.originOf(entry.reason)
            ?: return "was parked or re-parked by V10"
        val execution = blocking { source.execution(origin) } ?: return null
        return protectedImportedReason(entry, execution)
    }

    private fun protectedImportedReason(entry: ParkedAggregate, execution: NineXExecutionFailed): String? {
        val expectedLastRetryAt = execution.retryAt.takeIf { execution.retries > 0 }
        val newerV10Retry = entry.lastRetryAt != null &&
            (expectedLastRetryAt == null || entry.lastRetryAt!! > expectedLastRetryAt)
        if (entry.retries > execution.retries || newerV10Retry) {
            return "was retried in V10 (${entry.retries} retries vs 9.x ${execution.retries})"
        }
        val expectedRecoverable = CompensationPlan.recoverableOf(execution.recoverable)
        val expectedSpec = ParkedRetrySpec.of(
            execution.maxRetries,
            execution.minBackoff.seconds,
            execution.executionTimeout.seconds,
        )
        val marksDiffer = entry.recoverable != expectedRecoverable || entry.retrySpec != expectedSpec
        val nineXUnchanged = execution.retries <= entry.retries && execution.executeAt <= entry.failedAt
        if (entry.revision > 0 && marksDiffer && nineXUnchanged) {
            return "has operator marks modified in V10 (recoverable=${entry.recoverable}, retrySpec=${entry.retrySpec})"
        }
        return null
    }

    /** Resolves each entry the import parked whose 9.x execution no longer stands for it; returns how many. */
    private suspend fun converge(): Long {
        val ledger = ledger()
        var resolved = 0L
        val onPageEnd = {
            stopIfAsked(running) {
                "converging 9.x compensation, " + importResumes(options.dryRun, options.restart)
            }
        }
        plan.compensation.importedEntries(ledger, source, options.pageSize, onPageEnd) { entry, execution ->
            ledger.resolveAnywhere(entry.subscription, entry.ref)
            report(
                "RESOLVED ${entry.subscription.name} ${entry.ref} from v${entry.fromVersion}: the 9.x execution " +
                    "${execution ?: CompensationPlan.originOf(entry.reason)} it was imported for is " +
                    statusOf(execution),
            )
            resolved++
        }
        return resolved
    }

    private suspend fun partitionOf(ref: AggregateRef): Int =
        Partitioner.partitionOf(ref, partitionsOf(ref.type.context))

    private suspend fun import(execution: NineXExecutionFailed): Outcome {
        val compensation = plan.compensation
        if (!compensation.covers(execution.function)) {
            return Outcome.OTHER
        }
        val target = compensation.parkedOf(execution, ::partitionOf)
        if (target is ParkedTarget.Unresolved) {
            return unresolved(execution, target.reason)
        }
        val entry = (target as ParkedTarget.Parked).entry
        if (options.dryRun) {
            return Outcome.IMPORTED
        }
        if (logOf(entry.ref.type.context).positionOf(entry.ref, entry.fromVersion) == null) {
            return unresolved(execution, "the V10 log holds no version ${entry.fromVersion} of ${entry.ref}")
        }
        val ledger = ledger()
        val parked = ledger.parked(entry.subscription, entry.ref)
        if (parked != null && parked.fromVersion <= entry.fromVersion) {
            val restate = compensation.restateOf(parked, entry, execution) ?: return Outcome.ALREADY
            // Null when the entry changed since it was read: V10 or an operator wrote it, and it is theirs now.
            return if (ledger.amend(entry.subscription, entry.ref, restate) != null) Outcome.RESTATED else Outcome.ALREADY
        }
        if (!ledger.park(entry)) {
            return Outcome.ALREADY
        }
        if (parked != null) {
            // FailureLedger.park keeps the replaced later-version entry's retry state and advances failedAt on a tie
            // (#8988); restate the merged entry so this earlier execution's retry state stands while keeping any
            // tie-broken failedAt so fences for the replaced parking still reject (#9386, #9422).
            val merged = ledger.parked(entry.subscription, entry.ref)
            val restate = merged?.let { compensation.restateOf(it, entry, execution) }
            if (restate != null) {
                ledger.amend(entry.subscription, entry.ref, restate)
            }
        }
        return Outcome.IMPORTED
    }

    private fun unresolved(execution: NineXExecutionFailed, reason: String): Outcome {
        report("UNRESOLVED 9.x execution $execution: $reason; it is not imported")
        return Outcome.UNRESOLVED
    }

    private fun CompensationCheckpoint.counting(outcome: Outcome): CompensationCheckpoint = when (outcome) {
        Outcome.IMPORTED -> copy(imported = imported + 1)
        Outcome.ALREADY -> copy(already = already + 1)
        Outcome.RESTATED -> copy(already = already + 1, restated = restated + 1)
        Outcome.UNRESOLVED -> copy(unresolved = unresolved + 1)
        Outcome.OTHER -> copy(others = others + 1)
    }

    private fun CompensationCheckpoint.progress() =
        CompensationProgress(imported, already, unresolved, others, completed, resolved, restated)

    private enum class Outcome { IMPORTED, ALREADY, RESTATED, UNRESOLVED, OTHER }

    private companion object {
        const val MAX_PROTECTED_REPORTED = 5
    }
}

/**
 * The compensation comparison of `compare`, both ways: every unresolved 9.x execution this run imports has a V10
 * parked entry of its subscription and aggregate from its version or an earlier one, the one the import parked for
 * it saying what 9.x holds of it now ([CompensationPlan.restateOf]), and every entry the import parked still stands
 * for an unresolved execution. Counts the executions [compared], those that
 * [differ] and those [unresolved] (not imported, as the import reported them: no mapping or subscription that parks
 * them, or a version the log does not hold), and the imported entries that are [stale].
 */
internal data class CompensationComparisonResult(
    val compared: Long,
    val differ: Long,
    val unresolved: Long,
    val stale: Long = 0,
) {
    val passed: Boolean get() = differ == 0L && stale == 0L

    fun render(): String =
        "9.x compensation compared: $compared unresolved executions, $differ differ, $unresolved not imported; " +
            "$stale imported entries no longer unresolved in 9.x"
}

/** Compares the unresolved 9.x executions with the V10 parked entries, every execution on every run. */
internal class CompensationComparison(
    private val source: NineXCompensationSource,
    private val plan: MigrationPlan,
    private val logOf: suspend (String) -> EventLog,
    private val ledger: suspend () -> FailureLedger,
    private val pageSize: Int,
    private val report: (String) -> Unit = {},
    private val running: () -> Boolean = { true },
) {
    suspend fun compare(): CompensationComparisonResult {
        var result = CompensationComparisonResult(0, 0, 0)
        var after: String? = null
        do {
            val page = blocking { source.unresolved(after, pageSize) }
            page.filter { plan.compensation.covers(it.function) }.forEach { result = compare(it, result) }
            after = page.lastOrNull()?.id
            if (page.isNotEmpty()) {
                stopIfAsked(running) {
                    "the 9.x compensation compared up to the execution $after: its comparison records no position, so " +
                        "the next compare compares it again from the first execution"
                }
            }
        } while (page.isNotEmpty())
        var stale = 0L
        val onPageEnd = {
            stopIfAsked(running) {
                "comparing imported 9.x compensation entries: its comparison records no position, so the next " +
                    "compare compares it again from the first execution"
            }
        }
        plan.compensation.importedEntries(ledger(), source, pageSize, onPageEnd) { entry, execution ->
            report(
                "DIFFERS V10 ${entry.subscription.name} ${entry.ref} parked from v${entry.fromVersion}: the 9.x execution " +
                    "${execution ?: CompensationPlan.originOf(entry.reason)} it was imported for is " +
                    statusOf(execution),
            )
            stale++
        }
        return result.copy(stale = stale).also { report(it.render()) }
    }

    private suspend fun compare(
        execution: NineXExecutionFailed,
        result: CompensationComparisonResult,
    ): CompensationComparisonResult {
        val target = plan.compensation.parkedOf(execution) { Partitioner.partitionOf(it, logOf(it.type.context).partitions) }
            as? ParkedTarget.Parked ?: return result.copy(unresolved = result.unresolved + 1)
        val entry = target.entry
        if (logOf(entry.ref.type.context).positionOf(entry.ref, entry.fromVersion) == null) {
            return result.copy(unresolved = result.unresolved + 1)
        }
        val parked = ledger().parked(entry.subscription, entry.ref)
        val differs = when {
            parked == null -> "9.x ${entry.subscription.name} v${entry.fromVersion}, V10 (none)"
            parked.fromVersion > entry.fromVersion ->
                "9.x ${entry.subscription.name} v${entry.fromVersion}, V10 parked from v${parked.fromVersion}"
            plan.compensation.restateOf(parked, entry, execution) != null ->
                "9.x ${retryStateOf(entry)}, V10 ${retryStateOf(parked)}"
            else -> return result.copy(compared = result.compared + 1)
        }
        report("DIFFERS 9.x execution $execution: $differs")
        return result.copy(compared = result.compared + 1, differ = result.differ + 1)
    }
}

/**
 * Calls [stale] with each entry of [ledger] the import parked ([CompensationPlan.originOf]) that no longer stands for
 * its 9.x execution ([CompensationPlan.stillParks]), and that execution as [source] holds it now (null when gone).
 */
private suspend fun CompensationPlan.importedEntries(
    ledger: FailureLedger,
    source: NineXCompensationSource,
    pageSize: Int,
    onPageEnd: () -> Unit,
    stale: suspend (ParkedAggregate, NineXExecutionFailed?) -> Unit,
) {
    subscriptions.forEach { subscription ->
        var after: AggregateRef? = null
        do {
            val page = ledger.list(subscription, after, pageSize)
            page.forEach { entry ->
                CompensationPlan.originOf(entry.reason)?.let { origin ->
                    val execution = blocking { source.execution(origin) }
                    if (!stillParks(entry, execution)) {
                        stale(entry, execution)
                    }
                }
            }
            after = page.lastOrNull()?.ref
            if (page.isNotEmpty()) {
                onPageEnd()
            }
        } while (page.size == pageSize)
    }
}

/** Why [entry] is parked and its retry state, for a report. */
private fun retryStateOf(entry: ParkedAggregate): String =
    "${entry.retries} retries (the last at ${entry.lastRetryAt}) under ${entry.retrySpec}, ${entry.recoverable}, " +
        "failed at ${entry.failedAt}: ${entry.reason}"

/** How the 9.x [execution] an imported entry was parked for no longer stands for it, for a report. */
private fun statusOf(execution: NineXExecutionFailed?): String = when {
    execution == null -> "gone from 9.x"
    execution.deleted -> "skipped in 9.x"
    execution.status == NineXExecutionFailed.SUCCEEDED -> "succeeded in 9.x"
    else -> "no longer parked for that aggregate and version by this map"
}
