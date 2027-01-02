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

import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.migrate.MigrateData.Companion.FAILED
import me.ahoo.wow.migrate.MigrateData.Companion.OK
import java.io.PrintStream
import java.time.Instant

/**
 * `check` ([MigrateData]), and what of it `import` asks first: the map against the 9.x store and the V10 Manifests
 * ([mapping]), then the 9.x streams themselves ([DecodeCheck]): read with the V10 models under `--decode`, and without
 * it converted alone ([conversion]). It prints to [out], writes nothing, and stops at a page of the streams once
 * [running] says the stop signal came.
 */
internal class CheckCommand(
    private val out: PrintStream,
    private val plan: MigrationPlan,
    private val config: MigrationConfig,
    private val connections: MigrationConnections,
    private val running: () -> Boolean = { true },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** The checks, that of the streams once the map passed; [models] gives `--decode`'s V10 models, null without it. */
    suspend fun check(models: (() -> MigrationModels)?): Int {
        if (!mapping()) {
            if (models != null) {
                out.println("Decode check not run: the mapping check failed.")
            }
            return FAILED
        }
        val passed = if (models != null) decoding(models) else conversion(plan.aggregates.keys)
        leftOut()
        return if (passed) OK else FAILED
    }

    /** Whether the map passes ([MappingCheck]): its reads of the 9.x store block, inside [blocking]. */
    suspend fun mapping(): Boolean {
        val report = blocking { mappingReport() }
        out.println(report.render())
        return report.passed
    }

    private fun mappingReport(): MappingReport = MappingCheck(plan).check(
        connections.source.inventoryOrFail(),
        connections.reservations.prepareKeys(),
        connections.compensation?.inventory(),
        connections.source::tenantsOf,
        (connections.source as? CommitTimeIndexed)?.missingCommitTimeIndexes(plan.aggregates.keys).orEmpty(),
        connections.snapshots::deleted,
        connections.source.missingWalkIndexes(plan.aggregates.keys),
        TagReader.of(connections.source, connections.snapshots),
        connections.source::ownersOtherThanIds,
        connections.source::instancesOwnedById,
        connections.source::instancesOutsideTenant,
        connections.reservations::undated,
    )

    /**
     * Reads each reserved key and each unresolved execution as the import does, which comes to them after the streams:
     * one that does not read, or that V10 cannot park, ends the check by its name (#10410). Warns, whatever the target,
     * of each the import leaves out, with the reason the import gives: a person learns of it, and of the way out, before
     * the import starts (#10685).
     */
    private suspend fun leftOut() {
        plan.reservations.forEach { (name, reservation) -> keysLeftOut(name, reservation) }
        connections.compensation?.let { executionsLeftOut(it) }
    }

    /** Warns of the keys of the `PrepareKey` [name] without a V10 owner, and of the pending ones; an expired one is held by no one. */
    private suspend fun keysLeftOut(name: String, reservation: ReservationPlan) {
        val keys = connections.reservations
        pages({ after: NineXPreparedKey? -> blocking { keys.keys(name, after?.key, config.pageSize) } }) { page ->
            val now = clock()
            val owners = blocking { reservation.ownersOf(page.filter { it.confirmed }, connections.source) }.iterator()
            page.forEach { key ->
                if (key.confirmed) {
                    (owners.next() as? KeyOwner.Unresolved)
                        ?.let { warnLeftOut("PrepareKey $key", it.reason, wayOutOf(key, it)) }
                } else if (!key.expired(now)) {
                    val until = Instant.ofEpochMilli(checkNotNull(key.ttlAt))
                    val pending = "it is pending, its time to live not over until $until"
                    warnLeftOut("PrepareKey $key", pending, "let 9.x confirm or release it")
                }
            }
        }
    }

    /** What to do about [key], which has no V10 [owner]; null when a person left its owner out. */
    private fun wayOutOf(key: NineXPreparedKey, owner: KeyOwner.Unresolved): String? = when {
        owner.excluded -> null
        !plan.keepsNul && key.holdingNul() != null -> "reserve another key for its owner in 9.x"
        else -> "correct it in 9.x, or the map's ownerId,"
    }

    /**
     * Warns of the unresolved [executions] V10 cannot park, and of those that failed on a version the 9.x store does not
     * hold: the import finds none in the V10 log, which it fills from that store.
     */
    private suspend fun executionsLeftOut(executions: NineXCompensationSource) {
        pages({ after: NineXExecutionFailed? ->
            blocking { executions.unresolved(after?.id, config.pageSize) }
        }) { page ->
            val covered = page.filter { plan.compensation.covers(it.function) }
            val stored = storedVersions(covered)
            covered.forEach { execution ->
                // Throws for one that would stop the import.
                val reason = when (val target = plan.compensation.parkedOf(execution) { 0 }) {
                    is ParkedTarget.Unresolved -> target.reason
                    is ParkedTarget.Parked -> if (execution in stored) {
                        null
                    } else {
                        "the 9.x store holds no version ${target.entry.fromVersion} of " +
                            RefusedIds.shown("${execution.aggregate}/${execution.aggregateId}")
                    }
                }
                reason?.let { warnLeftOut("9.x execution $execution", it, "retry or skip it in 9.x") }
            }
        }
    }

    /**
     * Those of [executions] whose version of their instance the 9.x store holds: one call of the store for each aggregate
     * the map imports, and none for an execution of any other, of an instance the map excludes, or of an id V10 refuses:
     * the first two are left out whatever it holds, and it holds no stream of the last, as the mapping check passed. No id
     * asked for is thus longer than V10 takes, so the ids of one read stay far below the size a MongoDB query may have.
     */
    private suspend fun storedVersions(executions: List<NineXExecutionFailed>): Set<NineXExecutionFailed> =
        executions.filter {
            it.aggregate in plan.aggregates &&
                !plan.excludes(it.aggregate, it.aggregateId.id) &&
                RefusedIds.reasonOf(it.aggregateId.id) == null
        }.groupBy { it.aggregate }.flatMap { (aggregate, failed) ->
            val tenants = blocking { connections.source.tenantsAt(aggregate, failed.map(::streamOf)) }
            failed.filter { it.aggregateId.tenantId in tenants[streamOf(it)].orEmpty() }
        }.toSet()

    /** Where the stream [execution] failed on stands, in its tenant or another. */
    private fun streamOf(execution: NineXExecutionFailed) = NineXStreamKey(execution.aggregateId.id, execution.version)

    private fun warnLeftOut(subject: String, reason: String, way: String?) {
        val advice = way?.let { "; $it before the cut-over" }.orEmpty()
        out.println("WARNING the ${RefusedIds.shown(subject)} will not be imported: $reason$advice")
    }

    /** Hands [each] page [read] gives after the last item of the one before, from the first, to the end. */
    private inline fun <T : Any> pages(read: (T?) -> List<T>, each: (List<T>) -> Unit) {
        var last: T? = null
        do {
            val page = read(last)
            each(page)
            last = page.lastOrNull()
        } while (last != null)
    }

    /**
     * [conversion] of the aggregates whose import has not begun by [checkpoints], before their first stream is imported:
     * a run again would read the others' streams twice, inside the write stop of a final pass.
     */
    suspend fun conversion(checkpoints: ImportCheckpoints): Boolean {
        val (begun, first) = plan.aggregates.keys.partition { checkpoints.of(it) != null }
        if (begun.isNotEmpty()) {
            out.println(
                "The import of $begun has begun, so their 9.x streams are not converted first again: after a change of " +
                    "the map, check converts them.",
            )
        }
        return conversion(first)
    }

    /**
     * Whether every stream of [aggregates] converts to what the target keeps, each that does not printed: the import
     * appends in order, so one it met on its way would stop it after others were imported (#10410).
     */
    private suspend fun conversion(aggregates: Collection<NineXAggregate>): Boolean {
        if (aggregates.isEmpty()) {
            return true
        }
        out.println("Converting the 9.x streams of $aggregates, as the import converts them.")
        val unconverted = streams(aggregates, null).sumOf { it.unconverted }
        out.println(
            if (unconverted == 0L) {
                "Conversion check passed: every 9.x stream converts" +
                    if (plan.keepsNul) "." else ", and none holds a text PostgreSQL does not take."
            } else {
                "Conversion check failed: $unconverted 9.x streams would stop the import, each named above."
            },
        )
        return unconverted == 0L
    }

    /**
     * Whether the V10 models read every 9.x event of the mapped aggregates, and each of its fields but those a class
     * gives up by name; prints each event that does not read, and the unread fields by event type.
     */
    private suspend fun decoding(models: () -> MigrationModels): Boolean {
        val failed = streams(plan.aggregates.keys, blocking { models() }).filterNot { it.passed }
        if (failed.isEmpty()) {
            out.println("Decode check passed: the V10 models read every 9.x event.")
            return true
        }
        val unreadEntries = failed.flatMap { it.unread.values }
        val unreadTypes = failed.flatMap { it.unread.keys }.distinct().size
        val unreadAdvice = buildString {
            if (unreadEntries.any { it.hasCurrent }) {
                append(" Read each unread field or name it in @JsonIgnoreProperties on its class.")
            }
            if (unreadEntries.any { it.hasUpgraded }) {
                append(" Remove each @Upgrade leftover in @Upgrade, read it, or name it in @JsonIgnoreProperties.")
            }
            if (unreadEntries.any { it.hasLifecycle }) {
                append(
                    " Map any 9.x event with extra fields to a V10 domain event composed with lifecycle instead of " +
                        "directly to a wow.lifecycle.* event, and remove any extra entries from lifecycle.fields.",
                )
            }
        }
        out.println(
            "Decode check failed: ${failed.sumOf { it.failed.values.sum() }} 9.x events of " +
                "${failed.flatMap { it.failed.keys }.distinct().size} types do not read, and " +
                "${failed.sumOf { it.unconverted }} streams do not convert" +
                (if (unreadTypes == 0) "." else ", and $unreadTypes event types hold unread fields.") +
                (if (failed.all { it.failed.isEmpty() }) "" else " Give each type an @Upgrade that cleans its old shape.") +
                unreadAdvice,
        )
        return false
    }

    private suspend fun streams(aggregates: Collection<NineXAggregate>, models: MigrationModels?): List<DecodeReport> {
        val checking = DecodeCheck(
            source = connections.source,
            plan = plan,
            models = models,
            options = config.options(),
            report = { out.println(it.render()) },
            codec = EventCodec(),
            running = running,
        )
        return aggregates.map { checking.check(it).also { report -> out.println(report.render()) } }
    }
}

/**
 * What this store holds, for `draft-map` and `check`; a store without a single event stream fails, naming the database
 * it reads: one whose name is wrong reads as an empty store.
 */
internal fun NineXEventSource.inventoryOrFail(): List<NineXInventory> = inventory().ifEmpty {
    throw MigrationException(
        "$store holds no 9.x event stream: check source.database, and the variable an env: value names.",
    )
}
