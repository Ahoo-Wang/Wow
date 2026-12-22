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
 * ([mapping]), then every 9.x stream converted when the target does not keep every text 9.x's store holds
 * ([conversion]), then with `--decode` every 9.x event read with the V10 models. It prints to [out], and writes
 * nothing.
 */
internal class CheckCommand(
    private val out: PrintStream,
    private val plan: MigrationPlan,
    private val config: MigrationConfig,
    private val connections: MigrationConnections,
) {
    /** The checks, those of the streams once the map passed; [models] gives `--decode`'s V10 models, null without it. */
    suspend fun check(models: (() -> MigrationModels)?): Int {
        if (!mapping()) {
            if (models != null) {
                out.println("Decode check not run: the mapping check failed.")
            }
            return FAILED
        }
        // Both, so that one run names every stream to mend.
        val converts = conversion(plan.aggregates.keys)
        val decodes = models == null || decoding(models)
        return if (converts && decodes) OK else FAILED
    }

    /** Whether the map passes ([MappingCheck]), and the checkpoints can record what it excludes ([positionProblem]). */
    suspend fun mapping(): Boolean {
        // Its reads of the 9.x store block.
        val found = blocking { mappingReport() }
        val report = found.copy(problems = found.problems + listOfNotNull(positionProblem()))
        out.println(report.render())
        return report.passed
    }

    /**
     * The problem of the instances the map excludes whose id holds U+0000, when the checkpoints are kept in a target
     * that does not keep it: a walk passes over them, and could not record that it stands at one. Null when none is.
     */
    private fun positionProblem(): String? = plan.map.excluded.mapNotNull { it.excludedStream()?.second }
        .filter { config.checkpointName != null && !plan.keepsNul && NineXBson.NUL in it }
        .takeIf { it.isNotEmpty() }
        ?.let { "the map excludes ${it.joinToString(transform = RefusedIds::quoted)}, and $CHECKPOINTS_KEEP_NO_NUL" }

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
    )

    /**
     * Whether every stream of [aggregates] converts to what the target keeps ([ConversionCheck]), each that does not
     * printed. A target that keeps every text of 9.x's store has nothing to find there, and none is read for it.
     */
    suspend fun conversion(aggregates: Collection<NineXAggregate>): Boolean {
        if (plan.keepsNul || aggregates.isEmpty()) {
            return true
        }
        val checking = ConversionCheck(connections.source, plan, config.options(), out::println)
        val reports = aggregates.map { checking.check(it).also { report -> out.println(report.render()) } }
        val unconverted = reports.sumOf { it.unconverted }
        out.println(
            if (unconverted == 0L) {
                "Conversion check passed: the target keeps every 9.x stream."
            } else {
                "Conversion check failed: $unconverted 9.x streams would stop the import, each named above."
            },
        )
        return unconverted == 0L
    }

    /** Whether the V10 models read every 9.x event of the mapped aggregates ([DecodeCheck]); each unread is printed. */
    private suspend fun decoding(models: () -> MigrationModels): Boolean {
        val decoding = DecodeCheck(
            source = connections.source,
            plan = plan,
            models = blocking { models() },
            options = config.options(),
            report = { out.println(it.render()) },
        )
        val reports = plan.aggregates.keys.map { decoding.check(it).also { report -> out.println(report.render()) } }
        val failed = reports.filterNot { it.passed }
        if (failed.isEmpty()) {
            out.println("Decode check passed: the V10 models read every 9.x event.")
            return true
        }
        out.println(
            "Decode check failed: ${failed.sumOf { it.failed.values.sum() }} 9.x events of " +
                "${failed.flatMap { it.failed.keys }.distinct().size} types do not read, and " +
                "${failed.sumOf { it.unconverted }} streams do not convert. Give each type an @Upgrade that cleans " +
                "its old shape.",
        )
        return false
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
