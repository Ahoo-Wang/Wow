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
import me.ahoo.wow.api.decide.ReservationTenancy
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import java.nio.charset.StandardCharsets
import java.util.Arrays
import java.util.TreeSet
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

/**
 * The 9.x `PrepareKey` [mapping] whose keys instances of [aggregate] own; [keepsNul] says whether the target keeps a key
 * holding U+0000 ([MigrationPlan.keepsNul]), and [exclusionOf] gives the entry excluding an instance of the 9.x
 * aggregate by its id ([MigrationPlan.exclusionOf]).
 */
internal class ReservationPlan(
    val aggregate: AggregatePlan,
    val mapping: ReservationMapping,
    private val keepsNul: Boolean,
    private val exclusionOf: (NineXAggregate, String) -> Exclusion?,
) {
    /**
     * The V10 owner and scope of the confirmed 9.x [key]: the instance whose id the value holds, in
     * the tenant its 9.x streams record, which [source] finds; the key's tenant is the owner's, or the system tenant
     * for a [ReservationTenancy.SYSTEM] mapping. Why it has none when the value holds no id, the map excludes the
     * instance, no stream has the id, or streams of several tenants do.
     */
    fun ownerOf(key: NineXPreparedKey, source: NineXEventSource): KeyOwner =
        ownersOf(listOf(key), source).single()

    /**
     * Resolves the V10 owners of all [keys] in one batched 9.x tenant query ([NineXEventSource.tenantsOf], #7954),
     * preserving the input order and identical unresolved reasons as [ownerOf].
     */
    fun ownersOf(keys: List<NineXPreparedKey>, source: NineXEventSource): List<KeyOwner> {
        if (keys.isEmpty()) {
            return emptyList()
        }
        val candidateIds = arrayOfNulls<String>(keys.size)
        val unresolved = arrayOfNulls<KeyOwner.Unresolved>(keys.size)
        val toLookup = ArrayList<String>(keys.size)
        keys.forEachIndexed { index, key ->
            val id = key.ownerId(mapping.ownerId)
            unresolved[index] = refusalOf(key, id)?.let(KeyOwner::Unresolved) ?: run {
                candidateIds[index] = id
                toLookup += id!!
                null
            }
        }
        val tenantsById = if (toLookup.isEmpty()) emptyMap() else source.tenantsOf(aggregate.source, toLookup)
        return keys.indices.map { index ->
            unresolved[index] ?: ownerForTenant(candidateIds[index]!!, tenantsById[candidateIds[index]!!].orEmpty())
        }
    }

    /** Why [key], whose value names the owner [id], is not imported, whatever 9.x holds of that owner; null when it may be. */
    private fun refusalOf(key: NineXPreparedKey, id: String?): String? = when {
        !keepsNul && NineXBson.NUL in key.key -> "it holds \\u0000, which PostgreSQL keeps in no text"
        id != null -> exclusionOf(aggregate.source, id)
            ?.let { "its owner, the ${it.subject()}, is excluded: ${it.reason}" }
        mapping.ownerId == null -> "its value is not an id"
        else -> "its value has no id at ${mapping.ownerId}"
    }

    private fun ownerForTenant(id: String, tenants: List<String>): KeyOwner {
        val tenantId = tenants.singleOrNull() ?: return KeyOwner.Unresolved(
            if (tenants.isEmpty()) {
                "no 9.x stream of ${aggregate.source} has the id $id"
            } else {
                "the id $id of ${aggregate.source} is in the tenants $tenants"
            },
        )
        if (tenantId.isBlank()) {
            return KeyOwner.Unresolved("the streams of its owner $id of ${aggregate.source} record no tenant")
        }
        val owner = aggregate.target.ref(tenantId, id)
        val scopeTenant = if (mapping.tenancy == ReservationTenancy.SYSTEM) ReservationScope.SYSTEM_TENANT else tenantId
        return KeyOwner.Found(owner, ReservationScope.of(aggregate.target, scopeTenant, mapping.namespace))
    }
}

/** The V10 owner of a 9.x key, or why it has none. */
internal sealed interface KeyOwner {
    /** The key is reserved in [scope] for [owner]. */
    data class Found(val owner: AggregateRef, val scope: ReservationScope) : KeyOwner

    /** No single V10 owner, for [reason]: the key is not imported. */
    data class Unresolved(val reason: String) : KeyOwner
}

/**
 * Where [ReservationImporter] spent its time across a pass (#7955): reading 9.x keys ([readMillis]), batch-querying
 * 9.x owner tenants ([tenantsMillis]), batch-looking up existing V10 reservations ([lookupMillis]), batch-confirming
 * V10 reservations ([confirmMillis]), and recording keys/checkpoints ([checkpointMillis]).
 */
internal data class ReservationPhases(
    val readMillis: Long = 0,
    val tenantsMillis: Long = 0,
    val lookupMillis: Long = 0,
    val confirmMillis: Long = 0,
    val checkpointMillis: Long = 0,
) {
    fun render(): String =
        "worker time: read 9.x ${seconds(readMillis)}, tenants 9.x ${seconds(tenantsMillis)}, " +
            "lookup V10 ${seconds(lookupMillis)}, confirm V10 ${seconds(confirmMillis)}, " +
            "checkpoints ${seconds(checkpointMillis)}"
}

/**
 * The reservation import of one 9.x `PrepareKey` since it started: the confirmed keys [imported] and those [already]
 * reserved alike in V10, the [pending] and [expired] keys skipped, and the [unresolved] ones without a single owner.
 * Reports rate ([keysPerSecond]), share done and ETA when [total] is known, and elapsed time plus [phases] once [done]
 * (#7955).
 */
internal data class ReservationProgress(
    val name: String,
    val imported: Long,
    val already: Long,
    val pending: Long,
    val expired: Long,
    val unresolved: Long,
    val done: Boolean,
    val released: Long = 0,
    val elapsedMillis: Long = 0,
    val total: Long? = null,
    val handledInRun: Long = imported + already + pending + expired + unresolved,
    val phases: ReservationPhases = ReservationPhases(),
) {
    /** Keys handled per second in this run. */
    val keysPerSecond: Double get() = ratePerSecond(handledInRun, elapsedMillis)

    fun render(): String {
        val count = imported + already + pending + expired + unresolved
        val rate = keysPerSecond
        return buildString {
            append("PrepareKey $name reservations${if (done) " done" else ""}: $count keys, ")
            append("$imported imported, $already already there, $pending pending and $expired expired skipped, ")
            append("$unresolved without an owner")
            if (released > 0) {
                append("; $released imported keys released, 9.x no longer confirming them to that owner")
            }
            append(", ${formatRate(rate, "keys")}")
            if (done) {
                append(" in ${seconds(elapsedMillis)}; ${phases.render()}")
            } else {
                appendProgressEta(count, total, rate)
            }
        }
    }
}

/**
 * Imports the 9.x `PrepareKey` reservations into the V10 reservation store,
 * after the event streams of the aggregate that owns them, so a key 9.x holds is not free in V10 at the
 * cut-over:
 *
 * - **Confirmed keys only.** A key 9.x prepared forever is confirmed for its owner ([ReservationStore.confirm]); one
 *   prepared with a time to live is a decision still in flight, or one that never committed, and is skipped, as is an
 *   expired one.
 * - **Owner and tenant.** The owner is the instance whose id the 9.x value holds, in the tenant its 9.x streams record
 *   ([ReservationPlan.ownerOf]); a key whose owner is not found is reported and not imported.
 * - **Idempotent.** A key V10 already holds confirmed for the same owner is skipped; one another owner holds stops the
 *   import with a [MigrationException] naming both owners.
 * - **Convergent**. 9.x keeps serving while the migration runs: a key it released (`rollback`) or
 *   gave to another owner (`reprepare`) after an import confirmed it must not stay held in V10. The import records
 *   each key it confirms ([ImportedKeys]) before confirming it; a walk that starts from the first key (the first one,
 *   or the final `--restart`) first releases every recorded key V10 still holds for the recorded owner that 9.x no
 *   longer confirms to that owner, then confirms the keys 9.x holds now, so a key that moved is confirmed for its new
 *   owner. A key V10 holds without such a record, which V10 took itself, is never released.
 * - **Checkpointed.** Keys are walked in key order, a page of [ImportOptions.pageSize] at a time,
 *   [ImportOptions.concurrency] at a time, and the checkpoint ([ReservationCheckpoint]) moves after each page;
 *   [ImportOptions.restart] walks every key again. A dry run reads and resolves every key and writes nothing.
 */
internal class ReservationImporter(
    private val source: NineXEventSource,
    private val reservations: NineXReservationSource,
    private val plan: MigrationPlan,
    private val store: suspend () -> ReservationStore,
    private val checkpoints: CheckpointRepository,
    private val options: ImportOptions = ImportOptions(),
    private val progress: (ReservationProgress) -> Unit = {},
    private val report: (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val imported: ImportedKeys = InMemoryImportedKeys(),
    private val running: () -> Boolean = { true },
    private val batchOps: (suspend () -> ReservationBatchOps)? = null,
) {
    /** Imports the keys of the 9.x `PrepareKey` [name] not yet imported, and marks its import complete. */
    suspend fun importAll(name: String): ReservationProgress {
        val reservationPlan = plan.reservations[name]
            ?: throw MigrationException("migration-map.json does not map the 9.x PrepareKey $name.")
        // A dry run of the streams records no checkpoint: it reads the keys whatever the streams' import stands at.
        if (!options.dryRun && checkpoints.load().of(reservationPlan.aggregate.source)?.completed != true) {
            throw MigrationException(
                "The full import of ${reservationPlan.aggregate.source} has not completed: import its streams before " +
                    "the PrepareKey $name.",
            )
        }
        val startedAt = clock()
        val total = blocking { reservations.count(name) }
        val phaseStats = PhaseStats()
        var handledInRun = 0L
        var checkpoint = checkpoints.load().reservationsOf(name)?.takeUnless { options.restart } ?: ReservationCheckpoint()
        // The interrupted page was walked with a page size of a run of this walk: the largest recorded, or this one's.
        val pages = max(checkpoint.pageSize ?: options.pageSize, options.pageSize)
        val recorded = RecentKeys.ofPages(pages)
        if (!options.dryRun && !checkpoint.completed) {
            checkpoint = started(name, reservationPlan, checkpoint, recorded, pages, phaseStats)
        }
        val batch = if (options.dryRun) null else (batchOps?.invoke() ?: FallbackReservationBatchOps(store(), options.concurrency))
        while (!checkpoint.completed) {
            val page = timedPhase(phaseStats.read) {
                blocking { reservations.keys(name, checkpoint.after, options.pageSize) }
            }
            checkpoint = if (page.isEmpty()) {
                checkpoint.copy(completed = true)
            } else {
                val outcomes = processPage(name, reservationPlan, page, batch, recorded, phaseStats)
                handledInRun += page.size
                checkpoint.counted(page.last().key, outcomes)
            }
            timedPhase(phaseStats.checkpoint) { checkpoints.update { it.with(name, checkpoint) } }
            if (!checkpoint.completed) {
                progress(checkpoint.progress(name, clock() - startedAt, total, handledInRun, phaseStats.phases()))
                stopIfAsked(running) {
                    "the PrepareKey $name imported up to the key ${checkpoint.after}, " +
                        importResumes(options.dryRun, options.restart)
                }
            }
        }
        return checkpoint.progress(name, clock() - startedAt, total, handledInRun, phaseStats.phases()).also(progress)
    }

    /**
     * Imports one [page] of [name] in at most three batched round trips (#7954): one 9.x `$in` tenant lookup, one V10
     * batch read of existing reservations, and one V10 bulk confirm after recording the confirming keys in [imported].
     */
    private suspend fun processPage(
        name: String,
        reservationPlan: ReservationPlan,
        page: List<NineXPreparedKey>,
        batch: ReservationBatchOps?,
        recorded: RecentKeys,
        phaseStats: PhaseStats,
    ): List<KeyOutcome> {
        val now = clock()
        val outcomes = arrayOfNulls<KeyOutcome>(page.size)
        val confirmedIndices = ArrayList<Int>(page.size)
        val confirmedKeys = ArrayList<NineXPreparedKey>(page.size)
        page.forEachIndexed { index, key ->
            when {
                key.expired(now) -> outcomes[index] = KeyOutcome.EXPIRED
                !key.confirmed -> outcomes[index] = KeyOutcome.PENDING
                else -> {
                    confirmedIndices += index
                    confirmedKeys += key
                }
            }
        }
        if (confirmedKeys.isEmpty()) {
            return outcomes.map { it!! }
        }
        val resolvedOwners = timedPhase(phaseStats.tenants) {
            blocking { reservationPlan.ownersOf(confirmedKeys, source) }
        }
        val found = ArrayList<FoundKey>(confirmedKeys.size)
        confirmedIndices.forEachIndexed { pos, pageIndex ->
            val key = confirmedKeys[pos]
            when (val owner = resolvedOwners[pos]) {
                is KeyOwner.Unresolved -> {
                    report("UNRESOLVED PrepareKey $key: ${owner.reason}; the key is not imported")
                    outcomes[pageIndex] = KeyOutcome.UNRESOLVED
                }
                is KeyOwner.Found -> {
                    if (options.dryRun) {
                        outcomes[pageIndex] = KeyOutcome.IMPORTED
                    } else {
                        found += FoundKey(pageIndex, key, owner)
                    }
                }
            }
        }
        if (found.isNotEmpty()) {
            confirmFoundKeys(name, reservationPlan, found, checkNotNull(batch), recorded, phaseStats, outcomes)
        }
        return outcomes.map { it!! }
    }

    @Suppress("LongParameterList")
    private suspend fun confirmFoundKeys(
        name: String,
        reservationPlan: ReservationPlan,
        found: List<FoundKey>,
        batch: ReservationBatchOps,
        recorded: RecentKeys,
        phaseStats: PhaseStats,
        outcomes: Array<KeyOutcome?>,
    ) {
        val type = reservationPlan.aggregate.target
        val existing = timedPhase(phaseStats.lookup) {
            batch.findAll(type, found.map { ReservationKeyRef(it.owner.scope, it.key.key) })
        }
        val confirming = ArrayList<FoundKey>(found.size)
        for (entry in found) {
            val held = existing[ReservationKeyRef(entry.owner.scope, entry.key.key)]
            if (held != null && held.confirmed && held.owner == entry.owner.owner) {
                outcomes[entry.pageIndex] = KeyOutcome.ALREADY
            } else {
                confirming += entry
            }
        }
        if (confirming.isEmpty()) {
            return
        }
        timedPhase(phaseStats.checkpoint) {
            imported.add(
                confirming
                    .map { ImportedKey.of(name, it.key.key, it.owner.scope, it.owner.owner) }
                    .filter { recorded.add(it) },
            )
        }
        val confirmOutcomes = timedPhase(phaseStats.confirm) {
            batch.confirmAll(type, confirming.map { ReservationConfirm(it.owner.scope, it.key.key, it.owner.owner) })
        }
        confirming.zip(confirmOutcomes).forEach { (entry, outcome) ->
            if (outcome is ConfirmOutcome.Taken) {
                throw MigrationException(
                    "The 9.x PrepareKey ${entry.key} of ${entry.owner.owner} is held in V10 by ${outcome.by.owner} " +
                        "(${entry.owner.scope}), which this import did not confirm: release one of them, or map the " +
                        "PrepareKey to another namespace or tenancy.",
                )
            }
            outcomes[entry.pageIndex] = KeyOutcome.IMPORTED
        }
    }

    /**
     * [checkpoint] once its walk can go: a walk from the first key records its page size and converges first; a
     * resumed one puts in [recorded] the keys its interrupted page recorded, of at most [pages] keys, and saves [pages]
     * as the walk's page size, the largest any of its runs took, before it records a key.
     */
    private suspend fun started(
        name: String,
        reservationPlan: ReservationPlan,
        checkpoint: ReservationCheckpoint,
        recorded: RecentKeys,
        pages: Int,
        phaseStats: PhaseStats,
    ): ReservationCheckpoint {
        val after = checkpoint.after
        if (after == null) {
            // Saved first: a run stopped while it converges walks from the first key again, and so confirms the keys
            // that moved to another owner after it released them.
            val starting = checkpoint.copy(pageSize = options.pageSize)
            timedPhase(phaseStats.checkpoint) { checkpoints.update { it.with(name, starting) } }
            return starting.copy(released = converge(name, reservationPlan))
        }
        // A resumed run walks the interrupted page again; skip re-recording keys already written before the failure
        // (#9415): the recorded keys after the checkpoint nearest it in key order, those of the interrupted page among
        // them, whatever order the record reads in (#9851).
        nearestAfter(name, after, 2 * pages).forEach { recorded.add(it) }
        if (checkpoint.pageSize == pages) return checkpoint
        // The largest page any run of this walk took, saved before this one records a key: a resume of it finds them.
        val resumed = checkpoint.copy(pageSize = pages)
        timedPhase(phaseStats.checkpoint) { checkpoints.update { it.with(name, resumed) } }
        return resumed
    }

    /**
     * The at most [count] recorded keys of [name] after [after] in the walk's key order, MongoDB's order of strings,
     * smallest first: those a resumed walk reaches first, read with memory that follows [count], not the record. Twice
     * the largest page holds the interrupted pages' records while 9.x is unchanged between runs (at most two records of
     * a walked key, a kept one and one for a moved owner); keys 9.x removes or adds inside that range meanwhile can push
     * the farthest out, which are then recorded again: an extra record, never a lost one.
     */
    private suspend fun nearestAfter(name: String, after: String, count: Int): List<ImportedKey> {
        val nearest = TreeSet(KEY_ORDER)
        imported.forEach(name) { record ->
            if (WALK_ORDER.compare(record.key, after) > 0) {
                nearest += record
                if (nearest.size > count) nearest.pollLast()
            }
        }
        return nearest.toList()
    }

    /**
     * Releases each key the import confirmed that V10 still holds for the recorded owner and 9.x no longer confirms
     * to that owner, and forgets the recorded keys V10 no longer holds for theirs; returns how many it released. A
     * record repeated within a few pages of itself, as a resumed run repeats it, is kept once ([RecentKeys]); the keys
     * kept are not collected: the walk that follows finds them already held and records none of them again (#9851).
     */
    private suspend fun converge(
        name: String,
        reservationPlan: ReservationPlan,
    ): Long {
        val reservations = store()
        var released = 0L
        val seen = RecentKeys.ofPages(options.pageSize)
        imported.retain(name) { record ->
            stopIfAsked(running) {
                "converging PrepareKey $name before key ${record.key}, " +
                    importResumes(options.dryRun, options.restart)
            }
            if (!seen.add(record)) {
                false
            } else {
                when (reservationPlan.standing(record, reservations, this.reservations, source)) {
                    Standing.GONE -> false
                    Standing.CURRENT -> true
                    Standing.STALE -> {
                        reservations.release(record.scope(), record.key, record.owner(), ReservationStore.ANY_VERSION)
                        report(
                            "RELEASED PrepareKey $name/${record.key} of ${record.owner()}: 9.x no longer confirms it to them"
                        )
                        released++
                        false
                    }
                }
            }
        }
        return released
    }

    private fun ReservationCheckpoint.counted(after: String, outcomes: List<KeyOutcome>): ReservationCheckpoint {
        fun count(outcome: KeyOutcome) = outcomes.count { it == outcome }.toLong()
        return copy(
            after = after,
            imported = imported + count(KeyOutcome.IMPORTED),
            already = already + count(KeyOutcome.ALREADY),
            pending = pending + count(KeyOutcome.PENDING),
            expired = expired + count(KeyOutcome.EXPIRED),
            unresolved = unresolved + count(KeyOutcome.UNRESOLVED),
        )
    }

    private fun ReservationCheckpoint.progress(
        name: String,
        elapsedMillis: Long,
        total: Long?,
        handledInRun: Long,
        phases: ReservationPhases,
    ) = ReservationProgress(
        name = name,
        imported = imported,
        already = already,
        pending = pending,
        expired = expired,
        unresolved = unresolved,
        done = completed,
        released = released,
        elapsedMillis = elapsedMillis,
        total = total,
        handledInRun = handledInRun,
        phases = phases,
    )

    private enum class KeyOutcome { IMPORTED, ALREADY, PENDING, EXPIRED, UNRESOLVED }

    private class FoundKey(val pageIndex: Int, val key: NineXPreparedKey, val owner: KeyOwner.Found)

    private class PhaseStats {
        val read = AtomicLong()
        val tenants = AtomicLong()
        val lookup = AtomicLong()
        val confirm = AtomicLong()
        val checkpoint = AtomicLong()

        fun phases(): ReservationPhases = ReservationPhases(
            readMillis = read.get() / NANOS_PER_MILLI,
            tenantsMillis = tenants.get() / NANOS_PER_MILLI,
            lookupMillis = lookup.get() / NANOS_PER_MILLI,
            confirmMillis = confirm.get() / NANOS_PER_MILLI,
            checkpointMillis = checkpoint.get() / NANOS_PER_MILLI,
        )
    }
}

/** Where a key the import confirmed ([ImportedKey]) stands now. */
internal enum class Standing {
    /** V10 no longer holds it confirmed for the recorded owner: released, or never confirmed by a stopped run. */
    GONE,

    /** V10 holds it for the recorded owner, and 9.x still confirms it to that owner in that scope. */
    CURRENT,

    /** V10 holds it for the recorded owner, which 9.x no longer confirms it to: released or moved in 9.x. */
    STALE,
}

/** Where [record] stands in the V10 [store] and the 9.x [keys] ([Standing]). */
internal suspend fun ReservationPlan.standing(
    record: ImportedKey,
    store: ReservationStore,
    keys: NineXReservationSource,
    source: NineXEventSource,
): Standing {
    val held = store.find(record.scope(), record.key)
    if (held == null || !held.confirmed || held.owner != record.owner()) {
        return Standing.GONE
    }
    val current = blocking { keys.key(record.name, record.key) }
    if (current == null || !current.confirmed) {
        return Standing.STALE
    }
    val owner = blocking { ownerOf(current, source) }
    return if (owner == KeyOwner.Found(record.owner(), record.scope())) Standing.CURRENT else Standing.STALE
}

/**
 * The reservation comparison of `compare`, both ways: every confirmed 9.x key has a confirmed
 * V10 reservation of the same owner, and every key the import confirmed that V10 still holds for that owner is still
 * confirmed to it in 9.x. Counts the keys [compared], those that [differ] (missing, pending or another owner's in
 * V10), those [unresolved] (no single owner, so not imported), and the imported keys that are [stale] (released or
 * moved in 9.x).
 */
internal data class ReservationComparisonResult(
    val name: String,
    val compared: Long,
    val differ: Long,
    val unresolved: Long,
    val stale: Long = 0,
    val elapsedMillis: Long = 0,
    val total: Long? = null,
    val walked: Long = compared + unresolved,
    val done: Boolean = true,
) {
    val passed: Boolean get() = differ == 0L && stale == 0L

    /** Keys walked per second. */
    val keysPerSecond: Double get() = ratePerSecond(walked, elapsedMillis)

    fun render(): String = buildString {
        if (done) {
            append(
                "PrepareKey $name compared: $compared confirmed keys, $differ differ, $unresolved without an owner; "
            )
            append("$stale imported keys no longer confirmed to their owner in 9.x, ")
            append("${formatRate(keysPerSecond, "keys")} in ${seconds(elapsedMillis)}")
        } else {
            append("PrepareKey $name comparing: $walked keys, $compared confirmed, $differ differ, ")
            append("$unresolved without an owner, ${formatRate(keysPerSecond, "keys")}")
            appendProgressEta(walked, total, keysPerSecond)
        }
    }
}

/** Keys in the order the walk reads them: MongoDB's order of strings, by their UTF-8 bytes, unsigned. */
private val WALK_ORDER: Comparator<String> = Comparator { left, right ->
    Arrays.compareUnsigned(left.toByteArray(StandardCharsets.UTF_8), right.toByteArray(StandardCharsets.UTF_8))
}

/** Recorded keys by [WALK_ORDER], then by the rest of what they record: the records of one key for two owners are two. */
private val KEY_ORDER: Comparator<ImportedKey> = Comparator<ImportedKey> { left, right ->
    WALK_ORDER.compare(left.key, right.key)
}.thenBy { it.key }
    .thenBy { it.name }
    .thenBy { it.context }
    .thenBy { it.aggregate }
    .thenBy { it.tenantId }
    .thenBy { it.namespace }
    .thenBy { it.ownerTenantId }
    .thenBy { it.ownerId }

/** Compares the 9.x `PrepareKey`s with the V10 reservations, every key on every run. */
internal class ReservationComparison(
    private val source: NineXEventSource,
    private val reservations: NineXReservationSource,
    private val plan: MigrationPlan,
    private val store: suspend () -> ReservationStore,
    private val pageSize: Int,
    private val imported: ImportedKeys = InMemoryImportedKeys(),
    private val report: (String) -> Unit = {},
    private val running: () -> Boolean = { true },
    private val clock: () -> Long = System::currentTimeMillis,
    private val batchOps: (suspend () -> ReservationBatchOps)? = null,
) {
    suspend fun compare(name: String): ReservationComparisonResult {
        val reservationPlan = plan.reservations[name]
            ?: throw MigrationException("migration-map.json does not map the 9.x PrepareKey $name.")
        val startedAt = clock()
        val total = blocking { reservations.count(name) }
        val batch = batchOps?.invoke() ?: FallbackReservationBatchOps(store(), DEFAULT_CONCURRENCY)
        var result = ReservationComparisonResult(name, 0, 0, 0, total = total, walked = 0, done = false)
        var after: String? = null
        var walked = 0L
        do {
            val page = blocking { reservations.keys(name, after, pageSize) }
            if (page.isNotEmpty()) {
                result = comparePage(reservationPlan, page, batch, result)
                walked += page.size
                after = page.last().key
                report(result.copy(elapsedMillis = clock() - startedAt, walked = walked, done = false).render())
                stopIfAsked(running) {
                    "the PrepareKey $name compared up to the key $after: its comparison records no position, so the " +
                        "next compare compares it again from the first key"
                }
            }
        } while (page.isNotEmpty())
        var stale = 0L
        // A record repeated within a few pages of itself is counted once, as converge keeps it once (#9851).
        val seen = RecentKeys.ofPages(pageSize)
        val reservations = store()
        imported.forEach(name) { record ->
            stopIfAsked(running) {
                "comparing imported keys of PrepareKey $name before key ${record.key}: its comparison records no " +
                    "position, so the next compare compares it again from the first key"
            }
            if (seen.add(record) &&
                reservationPlan.standing(record, reservations, this.reservations, source) == Standing.STALE
            ) {
                report(
                    "DIFFERS PrepareKey $name/${record.key}: V10 ${record.owner()}, which 9.x no longer confirms it to"
                )
                stale++
            }
        }
        return result.copy(
            stale = stale,
            elapsedMillis = clock() - startedAt,
            walked = walked,
            done = true,
        ).also { report(it.render()) }
    }

    private suspend fun comparePage(
        reservationPlan: ReservationPlan,
        page: List<NineXPreparedKey>,
        batch: ReservationBatchOps,
        result: ReservationComparisonResult,
    ): ReservationComparisonResult {
        val confirmed = page.filter { it.confirmed }
        if (confirmed.isEmpty()) {
            return result
        }
        val owners = blocking { reservationPlan.ownersOf(confirmed, source) }
        var compared = result.compared
        var differ = result.differ
        var unresolved = result.unresolved
        val found = ArrayList<Pair<NineXPreparedKey, KeyOwner.Found>>(confirmed.size)
        confirmed.zip(owners).forEach { (key, owner) ->
            when (owner) {
                is KeyOwner.Unresolved -> unresolved++
                is KeyOwner.Found -> found += key to owner
            }
        }
        if (found.isNotEmpty()) {
            val existing = batch.findAll(
                reservationPlan.aggregate.target,
                found.map { (key, owner) -> ReservationKeyRef(owner.scope, key.key) },
            )
            for ((key, owner) in found) {
                val held = existing[ReservationKeyRef(owner.scope, key.key)]
                val v10 = when {
                    held == null -> "(none)"
                    held.owner != owner.owner -> held.owner.toString()
                    !held.confirmed -> "${held.owner} pending"
                    else -> {
                        compared++
                        continue
                    }
                }
                report("DIFFERS PrepareKey $key: 9.x ${owner.owner}, V10 $v10")
                compared++
                differ++
            }
        }
        return result.copy(compared = compared, differ = differ, unresolved = unresolved)
    }

    private companion object {
        const val DEFAULT_CONCURRENCY = 8
    }
}
