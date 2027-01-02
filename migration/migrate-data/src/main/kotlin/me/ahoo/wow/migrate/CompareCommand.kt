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
import me.ahoo.wow.migrate.MigrateData.Companion.DIFFERS
import me.ahoo.wow.migrate.MigrateData.Companion.FAILED
import me.ahoo.wow.migrate.MigrateData.Companion.OK
import me.ahoo.wow.migrate.MigrateData.Companion.RESTART
import java.io.PrintStream
import java.time.ZoneId

/**
 * `compare` ([MigrateData]): each 9.x snapshot against the V10 state rebuilt at its version ([StateComparison]), the
 * log against what 9.x committed since the import ([ImportCoverage]), the reserved keys ([ReservationComparison]) and
 * the parked entries ([CompensationComparison]), then the verdict it prints and its exit code. It writes to [out], and
 * rebuilds states with the [models] of a configuration. Each stops at a settled page once [running] says its stop
 * signal came ([stopIfAsked]).
 */
internal class CompareCommand(
    private val out: PrintStream,
    private val models: (MigrationConfig) -> MigrationModels,
    private val running: () -> Boolean = { true },
) {
    suspend fun compare(
        plan: MigrationPlan,
        config: MigrationConfig,
        connections: MigrationConnections,
        checkpoints: CheckpointRepository,
        keys: ImportedKeys,
        sample: Int,
        restart: Boolean,
    ): Int {
        val reports = compareStates(plan, config, connections, checkpoints, sample, restart)
        val differing = reports.filterNot { it.passed }
        val failed = reports.filter { it.failed > 0 }
        val missing = checkImports(plan, config, connections, checkpoints, restart)
        val differingKeys = compareReservations(plan, config, connections, keys)
        val executions = compareCompensation(plan, config, connections)
        val statesAndStreams = differing.isEmpty() && failed.isEmpty() && missing.isEmpty()
        if (statesAndStreams && differingKeys.isEmpty() && executions?.passed != false) {
            reportPassed(reports)
            return OK
        }
        reportMissing(missing)
        if (differing.isNotEmpty()) {
            out.println(
                "Comparison done: ${differing.sumOf { it.differing }} instances of ${differing.map { it.aggregate }} " +
                    "differ. Explain each kind of difference (a known 9.x defect or an intended change) before the " +
                    "cut-over.",
            )
        }
        reportKeys(differingKeys)
        if (executions?.passed == false) {
            out.println(
                "Comparison done: ${executions.differ} unresolved 9.x executions are not parked in V10, and " +
                    "${executions.stale} imported entries are no longer unresolved in 9.x: run the import again with " +
                    "$RESTART before the cut-over.",
            )
        }
        if (failed.isNotEmpty()) {
            // As the snapshot writing fails on an instance it cannot write: once every aggregate is done (orFailed).
            out.println(
                "FAILED ${failed.sumOf { it.failed }} instances of ${failed.map { it.aggregate }} were not compared, " +
                    "each printed above with the reason (a 9.x snapshot that does not read, a V10 state that does " +
                    "not rebuild, or a state that does not compare): fix them, then run compare again, which " +
                    "compares them again.",
            )
            return FAILED
        }
        return DIFFERS
    }

    private fun reportPassed(reports: List<ComparisonReport>) {
        val compared = reports.sumOf { it.compared }
        val instances = reports.sumOf { it.instances }
        val uncompared = reports.filter { it.compared == 0L }.map { it.aggregate }
        if (uncompared.isNotEmpty()) {
            out.println(
                "WARNING $uncompared had 0 instances compared against 9.x snapshots ($compared of $instances " +
                    "instances compared overall): state equivalence is unverified for them.",
            )
        }
        val stateSummary = if (compared == 0L) {
            "no states were compared (0 of $instances instances)"
        } else {
            "every state compared equals its 9.x snapshot ($compared of $instances instances)"
        }
        out.println(
            "Comparison done: $stateSummary, the log holds every stream 9.x " +
                "committed since the import, up to where the tail has read while it follows 9.x, every confirmed 9.x key " +
                "the map does not leave out is reserved for its owner, and every unresolved 9.x execution imported is parked; nothing " +
                "imported was released or resolved in 9.x since.",
        )
    }

    /** Compares each aggregate's 9.x snapshots with the states V10 rebuilds ([StateComparison]); the report of each. */
    private suspend fun compareStates(
        plan: MigrationPlan,
        config: MigrationConfig,
        connections: MigrationConnections,
        checkpoints: CheckpointRepository,
        sample: Int,
        restart: Boolean,
    ): List<ComparisonReport> {
        // A state that turns a date into an instant with the system's zone rebuilds in this one.
        out.println(
            "Comparing in the time zone ${ZoneId.systemDefault()}: run compare in the one 9.x ran in (TZ, or " +
                "-Duser.timezone), as a state that turns a date into an instant with the system's zone rebuilds in it.",
        )
        val comparison = StateComparison(
            snapshots = connections.snapshots,
            events = connections.source,
            plan = plan,
            models = blocking { models(config) },
            logOf = connections::logOf,
            checkpoints = checkpoints,
            options = compareOptions(config, sample, restart, connections.storeIdentities(plan.aggregates.keys)),
            report = out::println,
            codec = EventCodec(),
            running = running,
        )
        return plan.aggregates.keys.map { comparison.compare(it) }
    }

    /**
     * The options of a comparison of [sample] percent: compared again since the last comparison, it reads 9.x
     * from before then by the final pass's look-back window, which sizes the 9.x nodes' clock skew.
     */
    private suspend fun compareOptions(
        config: MigrationConfig,
        sample: Int,
        restart: Boolean,
        stores: StoreIdentities,
    ) = CompareOptions(
        pageSize = config.pageSize,
        concurrency = config.concurrency,
        sample = sample,
        restart = restart,
        // It reads every file of the class path and the Manifests the configuration names.
        fingerprint = blocking { ComparisonFingerprint.of(config, sample, stores) },
        lookbackMillis = config.final.lookbackMillis,
    )

    /** Compares the confirmed 9.x keys with the V10 reservations ([ReservationComparison]); the PrepareKeys that differ. */
    private suspend fun compareReservations(
        plan: MigrationPlan,
        config: MigrationConfig,
        connections: MigrationConnections,
        keys: ImportedKeys,
    ): List<ReservationComparisonResult> {
        val reservations = ReservationComparison(
            source = connections.source,
            reservations = connections.reservations,
            plan = plan,
            store = connections::reservationStore,
            batchOps = connections::reservationBatchOps,
            pageSize = config.pageSize,
            report = out::println,
            imported = keys,
            running = running,
        )
        return plan.reservations.keys.map { reservations.compare(it) }.filterNot { it.passed }
    }

    /** Checks that the log holds the streams 9.x committed since each full import ([ImportCoverage]); those it misses. */
    private suspend fun checkImports(
        plan: MigrationPlan,
        config: MigrationConfig,
        connections: MigrationConnections,
        checkpoints: CheckpointRepository,
        restart: Boolean,
    ): List<CoverageReport> {
        val coverage = ImportCoverage(
            source = connections.source,
            plan = plan,
            logOf = connections::logOf,
            checkpoints = checkpoints,
            options = CoverageOptions(
                pageSize = config.pageSize,
                concurrency = config.concurrency,
                lookbackMillis = config.lookbackMillis,
                marginMillis = config.final.lookbackMillis,
                restart = restart,
                maxTailAgeMillis = config.final.maxTailAgeMillis,
            ),
            report = out::println,
            running = running,
        )
        return plan.aggregates.keys.map { coverage.check(it) }.filterNot { it.passed }
    }

    /** Says what to do about the PrepareKeys that [differ]: a key without a single owner differs until it is corrected. */
    private fun reportKeys(differ: List<ReservationComparisonResult>) {
        if (differ.isNotEmpty()) {
            val ownerless = differ.sumOf { it.unresolved }
            val way = if (ownerless == 0L) {
                "run"
            } else {
                "correct in 9.x the $ownerless without a single owner, or the map's ownerId, then run"
            }
            out.println(
                "Comparison done: ${differ.sumOf { it.differ }} confirmed keys of the PrepareKeys " +
                    "${differ.map { it.name }} are not reserved for their owners in V10, and " +
                    "${differ.sumOf { it.stale }} imported keys are no longer confirmed to their owners in 9.x: $way " +
                    "the import again with $RESTART before the cut-over.",
            )
        }
    }

    private fun reportMissing(missing: List<CoverageReport>) {
        if (missing.isNotEmpty()) {
            out.println(
                "Comparison done: ${missing.sumOf { it.missing }} instances of ${missing.map { it.aggregate }} miss " +
                    "the latest stream 9.x committed to them since the import: before the cut-over, run import, " +
                    "which brings in what 9.x committed since the tail last read, or since the import where none ran; " +
                    "one committed before that needs one tail --once whose lookbackMillis reaches back to the " +
                    "earliest MISSING, or import $RESTART.",
            )
        }
    }

    /** Compares the unresolved 9.x executions with the V10 parked entries; null without a compensation database. */
    private suspend fun compareCompensation(
        plan: MigrationPlan,
        config: MigrationConfig,
        connections: MigrationConnections,
    ): CompensationComparisonResult? = connections.compensation?.let { compensation ->
        CompensationComparison(
            source = compensation,
            plan = plan,
            logOf = connections::logOf,
            ledger = connections::failureLedger,
            pageSize = config.pageSize,
            report = out::println,
            running = running,
        ).compare()
    }
}
