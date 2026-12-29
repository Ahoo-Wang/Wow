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

/**
 * Where [SnapshotWriter]'s workers spent their time across a run (#7955): walking 9.x ids or changed log entries
 * ([idsMillis]), reading V10 log streams ([readMillis]), replaying state and building snapshots ([replayMillis]),
 * writing snapshots ([saveMillis]), stamping access attributes ([stampMillis]), and saving checkpoints
 * ([checkpointMillis]).
 */
internal data class SnapshotPhases(
    val idsMillis: Long = 0,
    val readMillis: Long = 0,
    val replayMillis: Long = 0,
    val saveMillis: Long = 0,
    val stampMillis: Long = 0,
    val checkpointMillis: Long = 0,
) {
    fun render(): String =
        "worker time: read 9.x ids ${seconds(idsMillis)}, read log ${seconds(readMillis)}, " +
            "replay ${seconds(replayMillis)}, save snapshot ${seconds(saveMillis)}, " +
            "stamp ${seconds(stampMillis)}, checkpoints ${seconds(checkpointMillis)}"
}

/**
 * The snapshot writing of one 9.x aggregate since it started: [written] V10 snapshots written, [skipped] already in the
 * store at their version, and the instances whose snapshot [failed], named in [failedInstances] (null when more than
 * [SnapshotWriter.MAX_FAILED] did); when [caughtUp], those of one run of a completed walk alone: the [retried]
 * instances an earlier run could not write, then those the V10 log changed since. Reports rate ([instancesPerSecond]),
 * share done and ETA when [total] is known, and elapsed time plus [phases] once [done] (#7955). [incomplete] counts the
 * snapshots this run computed without a field of their events ([IncompleteSnapshots]).
 */
internal data class SnapshotProgress(
    val aggregate: NineXAggregate,
    val written: Long,
    val skipped: Long,
    val done: Boolean,
    val failed: Long = 0,
    val caughtUp: Boolean = false,
    val failedInstances: List<NineXAggregateId>? = emptyList(),
    val retried: Long = 0,
    val elapsedMillis: Long = 0,
    val total: Long? = null,
    val handledInRun: Long = written + skipped + failed,
    val phases: SnapshotPhases = SnapshotPhases(),
    val incomplete: Long = 0,
) {
    /** Instances handled per second in this run. */
    val instancesPerSecond: Double get() = ratePerSecond(handledInRun, elapsedMillis)

    fun render(): String {
        val count = written + skipped + failed
        val rate = instancesPerSecond
        val instances = when {
            caughtUp && retried > 0 ->
                " caught up: $count instances, $retried that an earlier run could not write and those the V10 log " +
                    "changed since"
            caughtUp -> " caught up: $count instances the V10 log changed since"
            done -> " done: $count instances"
            else -> ": $count instances"
        }
        return buildString {
            append("$aggregate snapshots$instances, $written V10 snapshots written, $skipped already there")
            append(failures())
            append(", ${formatRate(rate, "instances")}")
            if (done) {
                append(" in ${seconds(elapsedMillis)}; ${phases.render()}")
            } else {
                appendProgressEta(count, total, rate)
            }
        }
    }

    /** The instances that failed, by name; past the record, what the next run does instead. */
    private fun failures(): String = when {
        failed == 0L -> ""
        failedInstances == null ->
            ", $failed failed, more than ${SnapshotWriter.MAX_FAILED}, too many to record: the next run walks every " +
                "instance again, then catches up from where this walk started"
        else -> ", $failed failed: ${failedInstances.joinToString(", ")}"
    }
}
