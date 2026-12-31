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

package me.ahoo.wow.simulation

/**
 * I3: every raw tail ([TailOpen]), started from the beginning, the end or a checkpoint, delivers every entry committed
 * after its start once, in sequence order, each aggregate's versions in order, each entry the one the log committed at
 * its sequence, once it was committed and the tail had opened, and none at or before the tail's start; and it never
 * starts past a sequence that commits after it opened. The log's commits ([Commit], with their partition and sequence)
 * are the truth, and a run ends quiesced, so every commit a tail should deliver had the time to reach it.
 */
internal object TailChecks {
    fun check(events: List<Event>): List<Violation> {
        // What commits after the run closed its tails, no tail reads.
        val end = events.filterIsInstance<RunEnd>().firstOrNull()?.step ?: Long.MAX_VALUE
        val all = events.filterIsInstance<Commit>()
        val commits = all.filter { it.step < end }.groupBy { it.partition }
        val at = all.associateBy { it.partition to it.sequence }
        val deliveries = events.filterIsInstance<TailDelivered>().groupBy { it.tail }
        return events.filterIsInstance<TailOpen>().flatMap { open ->
            val delivered = deliveries[open.tail].orEmpty()
            checked(open, commits[open.partition].orEmpty(), delivered) + mismatched(open, delivered, at) +
                misplaced(open, delivered, at)
        }
    }

    /** The deliveries of [open]'s tail before their commit, before the tail opened, or not after its start. */
    private fun misplaced(
        open: TailOpen,
        delivered: List<TailDelivered>,
        at: Map<Pair<Int, Long>, Commit>,
    ): List<Violation> = delivered.flatMap { delivery ->
        val commit = at[delivery.partition to delivery.sequence]
        listOfNotNull(
            "before its commit at step ${commit?.step}".takeIf { commit != null && delivery.step <= commit.step },
            "before the tail opened at step ${open.step}".takeIf { delivery.step <= open.step },
            "at or before its start".takeIf { delivery.sequence <= open.after },
        ).map { misplaced ->
            Violation(
                "I3",
                "tail ${open.tail} (${open.start}, after ${open.after}) delivered ${delivery.sequence} at step " +
                    "${delivery.step}, $misplaced",
                listOfNotNull(open, commit, delivery),
            )
        }
    }

    /** The deliveries of [open]'s tail that are not the entry the log committed at their sequence. */
    private fun mismatched(
        open: TailOpen,
        delivered: List<TailDelivered>,
        at: Map<Pair<Int, Long>, Commit>,
    ): List<Violation> = delivered.mapNotNull { delivery ->
        val commit = at[delivery.partition to delivery.sequence]
        if (commit != null && commit.aggregate == delivery.aggregate && commit.version == delivery.version) {
            return@mapNotNull null
        }
        val logged = commit?.let { "${it.aggregate} at version ${it.version}" } ?: "nothing"
        Violation(
            "I3",
            "tail ${open.tail} (${open.start}, after ${open.after}) delivered ${delivery.aggregate} at version " +
                "${delivery.version} at ${delivery.sequence}, where the log committed $logged",
            listOfNotNull(open, commit, delivery),
        )
    }

    private fun checked(open: TailOpen, commits: List<Commit>, delivered: List<TailDelivered>): List<Violation> {
        fun violation(message: String, vararg evidence: Event) =
            Violation("I3", "tail ${open.tail} (${open.start}, after ${open.after}) $message", listOf(open, *evidence))
        val violations = ArrayList<Violation>()
        commits.firstOrNull { it.sequence <= open.after && it.step > open.step }?.let {
            violations += violation("started past ${it.sequence}, which committed after it opened", it)
        }
        delivered.zipWithNext().firstOrNull { (before, next) -> next.sequence <= before.sequence }?.let { (before, next) ->
            violations += violation("delivered ${next.sequence} after ${before.sequence}", before, next)
        }
        delivered.groupBy { it.aggregate }.values.forEach { ofAggregate ->
            ofAggregate.zipWithNext().firstOrNull { (before, next) -> next.version <= before.version }
                ?.let { (before, next) ->
                    violations += violation(
                        "delivered ${next.aggregate} at version ${next.version} after version ${before.version}",
                        before,
                        next,
                    )
                }
        }
        val seen = delivered.mapTo(HashSet()) { it.sequence }
        commits.firstOrNull { it.sequence > open.after && it.sequence !in seen }?.let {
            violations += violation("never delivered ${it.sequence}, committed at step ${it.step}", it)
        }
        return violations
    }
}
