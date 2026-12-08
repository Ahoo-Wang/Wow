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
 * I4: a node's state cache never gives a state behind what that run of the node (its node and incarnation: a restart
 * is a new process, with an empty cache) had been told before the take. It is told:
 * - by a commit its tail read ([Notice]);
 * - by a commit it made itself;
 * - by a duplicate a lookup found past the state it took (the [Answer] of a command it executed, [Exec]);
 * - by its partition's invalidation, after which only a state taken since may be put back.
 *
 * A take before it was told is allowed: that is the window until the owner's tail reads the commit. A node runs an
 * aggregate's commands one at a time in its lane, so each put belongs to the take before it.
 */
internal object CacheChecks {
    fun check(events: List<Event>): List<Violation> {
        val caches = Caches(events.filterIsInstance<Commit>().associate { it.aggregate to it.partition })
        events.forEach(caches::see)
        return caches.violations
    }

    /** What each run of each node knows of each aggregate, followed event by event, and the takes that went behind it. */
    private class Caches(private val partitionOf: Map<String, Int>) {
        private val known = HashMap<Pair<Writer, String>, Knowledge>()
        private val ranOn = HashMap<String, Exec>()
        private val aggregateOf = HashMap<String, String>()
        val violations = ArrayList<Violation>()

        private fun of(run: Writer, aggregate: String) = known.getOrPut(run to aggregate) { Knowledge() }

        fun see(event: Event) {
            when (event) {
                is Invoke -> aggregateOf[event.commandId] = event.aggregate
                is Exec -> ranOn[event.commandId] = event
                is Notice -> of(Writer(event.node, event.incarnation), event.aggregate).told(event.version, event)
                is Commit -> of(Writer(event.node, event.incarnation), event.aggregate).told(event.version, event)
                is Answer -> answered(event)
                is Invalidate -> partitionOf.filterValues { it == event.partition }.keys
                    .forEach { of(Writer(event.node, event.incarnation), it).invalidated(event) }
                is Take -> of(Writer(event.node, event.incarnation), event.aggregate).take(event)
                    ?.let { violations += it }
                is Put -> of(Writer(event.node, event.incarnation), event.aggregate).put()
                else -> Unit
            }
        }

        /**
         * A duplicate found past the state it took taught the run of the node that executed it where the aggregate is.
         * One found before anything was taken (a scheduled command's lookup comes first) leaves the cache as it was,
         * neither taken nor put: what the cache holds then is behind, and its next command meets the log.
         */
        private fun answered(answer: Answer) {
            val duplicate = answer.outcome as? Outcome.Duplicate ?: return
            val exec = ranOn[answer.commandId] ?: return
            val knowledge = of(Writer(exec.node, exec.incarnation), aggregateOf.getValue(answer.commandId))
            if (knowledge.takenAfter(exec.step)) knowledge.told(duplicate.version, answer)
        }
    }

    /** What a run of a node knows of one aggregate's place in the log, against which its cache's takes are checked. */
    private class Knowledge {
        /** The highest version the node was told of, and the event that told it. */
        private var told: Pair<Int, Event>? = null

        /** The partition's invalidation no put has been taken after yet. */
        private var invalidation: Invalidate? = null
        private var takenSince = false

        /** The step of the last take. */
        private var lastTake = -1L

        /** Whether the state was taken after [step]: on its lane, by the execution that began then. */
        fun takenAfter(step: Long): Boolean = lastTake > step

        fun told(version: Int, by: Event) {
            if (version > (told?.first ?: 0)) told = version to by
        }

        fun invalidated(by: Invalidate) {
            invalidation = by
            takenSince = false
        }

        fun take(take: Take): Violation? {
            lastTake = take.step
            val stale = take.version?.let { version -> behind(take, version) }
            if (invalidation != null) takenSince = true
            return stale
        }

        /** Why a take that gave [version] went behind what the node knew; null when it did not. */
        private fun behind(take: Take, version: Int): Violation? {
            val (known, by) = told ?: (0 to take)
            val invalidated = invalidation
            return when {
                known > version -> Violation(
                    "I4",
                    "node ${take.node} took ${take.aggregate} at version $version after it was told of version $known",
                    listOf(by, take),
                )
                invalidated != null && !takenSince -> Violation(
                    "I4",
                    "node ${take.node} took ${take.aggregate} at version $version, put back by a command that held " +
                        "it before its partition was invalidated",
                    listOf(invalidated, take),
                )
                else -> null
            }
        }

        fun put() {
            if (invalidation != null && takenSince) invalidation = null
        }
    }
}
