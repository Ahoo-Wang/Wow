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
 * A run that its stop signal (a `SIGTERM`, Ctrl-C) stopped at a settled page ([stopIfAsked]): [where] says where the
 * pass stood, its checkpoint recorded there, and where the next run resumes. [MigrateData] prints it as `STOPPED` and
 * answers it as a stopped tail; the JVM ends the process with the signal's code. It is not a [MigrationException]:
 * nothing failed.
 */
internal class RunStopped(val where: String) : RuntimeException(where)

/**
 * Stops the run here, once [running] says its stop signal came: called where a pass has settled a page and recorded
 * its checkpoint, so the run ends at the point the next one resumes from, which [where] says. A pass that runs pages
 * at once (the import's ranges, the export's partitions) stops the others with it, their pages in flight repeated by
 * the next run as a killed run's are.
 */
internal inline fun stopIfAsked(running: () -> Boolean, where: () -> String) {
    if (!running()) {
        throw RunStopped(where())
    }
}

/**
 * Where the next run of [command] resumes from the position a stop names; one given `--restart` again ([restart])
 * starts again from the first instead.
 */
internal fun resumes(command: String, restart: Boolean): String =
    if (restart) {
        "where the next $command resumes, unless it is given --restart again, which starts again from the first"
    } else {
        "where the next $command resumes"
    }

/**
 * Where the next import resumes from the position a stop names: none for a [dryRun], which records nothing. A pass
 * that walks [again] from the first (`--restart`, `--final`) is run again as it was: a plain import would resume this
 * pass alone, and leave the passes after it as the earlier import left them.
 */
internal fun importResumes(dryRun: Boolean, again: Boolean): String = when {
    dryRun -> "a dry run records nothing, so the next one reads from the first again"
    again ->
        "recorded there; this pass walks again from the first, so run the same import again (with --restart or " +
            "--final): a plain import would resume this pass alone and leave the passes after it as the import " +
            "before left them"
    else -> "where the next import resumes"
}

/**
 * Where a comparison again of [aggregate], stopped after [after], stood, and where the next resumes: after [recorded],
 * the last page it recorded, none past [StateComparison.MAX_RECORDED] instances differing or failing, nor with one
 * failing whose id holds U+0000 ([AgainCheckpoint.recordable]).
 */
internal fun againStopped(aggregate: NineXAggregate, after: String?, recorded: String?): String {
    if (recorded == after) {
        return "$aggregate compared again up to $after, where the next compare resumes"
    }
    val from = recorded?.let { "after $it" } ?: "from the first"
    return "$aggregate compared again up to $after; past ${StateComparison.MAX_RECORDED} instances differing or " +
        "failing, or with $NUL_UNRECORDED, it records no page, so the next compare resumes $from"
}

/** Why failed instances are not recorded, besides their number: one a PostgreSQL target's checkpoints cannot hold. */
internal const val NUL_UNRECORDED = "one failed whose id holds \\u0000, which not every checkpoint can record"

/** What the next snapshot run does after the catch-up [caught], stopped at its end. */
internal fun caughtUpNext(caught: SnapshotProgress): String = when {
    caught.failed == 0L -> "the next snapshot run goes on from there"
    caught.failedInstances == null ->
        "it could not write more than ${SnapshotWriter.MAX_FAILED} instances, so the next snapshot run walks every " +
            "instance again"
    else -> "the next snapshot run writes the ${caught.failed} instances it could not write first, then goes on"
}
