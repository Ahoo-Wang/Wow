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

import me.ahoo.wow.migrate.MigrateData.Companion.FAILED
import me.ahoo.wow.migrate.MigrateData.Companion.OK
import java.io.PrintStream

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
     * one that does not read, or that V10 cannot park, ends the check by its name (#10410). Warns of each the target
     * cannot hold: the import leaves them out, each by its name (`UNRESOLVED`), and goes on, so a person learns of
     * them, and of the way out, before it starts.
     */
    private suspend fun leftOut() {
        val keys = connections.reservations
        plan.reservations.keys.forEach { name ->
            pages({ after: NineXPreparedKey? -> blocking { keys.keys(name, after?.key, config.pageSize) } }) { key ->
                key.takeIf { it.confirmed }?.holdingNul()
                    ?.let { warnLeftOut("PrepareKey $key", it, "reserve another key for its owner in 9.x") }
            }
        }
        connections.compensation?.let { executions ->
            pages({ after: NineXExecutionFailed? ->
                blocking { executions.unresolved(after?.id, config.pageSize) }
            }) { execution ->
                if (plan.compensation.covers(execution.function)) {
                    // Throws for one that would stop the import; the import names each it leaves out.
                    plan.compensation.parkedOf(execution) { 0 }
                    plan.compensation.unstorableReason(execution)
                        ?.let { warnLeftOut("9.x execution $execution", it, "retry or skip it in 9.x") }
                }
            }
        }
    }

    private fun warnLeftOut(subject: String, reason: String, way: String) {
        if (plan.keepsNul) return
        out.println("WARNING the ${RefusedIds.shown(subject)} will not be imported: $reason; $way before the cut-over")
    }

    /** Hands [each] item of the pages [read] gives after the last item of the one before, from the first, to the end. */
    private inline fun <T : Any> pages(read: (T?) -> List<T>, each: (T) -> Unit) {
        var last: T? = null
        do {
            val page = read(last)
            page.forEach(each)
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

    /** Whether the V10 models read every 9.x event of the mapped aggregates, each that does not printed. */
    private suspend fun decoding(models: () -> MigrationModels): Boolean {
        val failed = streams(plan.aggregates.keys, blocking { models() }).filterNot { it.passed }
        if (failed.isEmpty()) {
            out.println("Decode check passed: the V10 models read every 9.x event.")
            return true
        }
        out.println(
            "Decode check failed: ${failed.sumOf { it.failed.values.sum() }} 9.x events of " +
                "${failed.flatMap { it.failed.keys }.distinct().size} types do not read, and " +
                "${failed.sumOf { it.unconverted }} streams do not convert." +
                if (failed.all { it.failed.isEmpty() }) "" else " Give each type an @Upgrade that cleans its old shape.",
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
