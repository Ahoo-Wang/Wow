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

/** An invariant a run broke: which, what happened, and the events that decide it. */
data class Violation(val invariant: String, val message: String, val evidence: List<Event>) {
    override fun toString(): String = "$invariant: $message\n" + evidence.joinToString("\n") { "  $it" }
}

/**
 * Decides the invariants of several writers from a run's [History] alone. The log's commits ([Commit]) are the truth:
 * each is recorded at the step its entry became visible.
 *
 * - **I1** A request id is committed at most once.
 * - **I2** A decide that does I/O does not begin for a request already committed. Two decides of one request that both
 *   began before its commit are allowed: two nodes may decide it at once, and its key lets one commit.
 * - **I4** A node's state cache never gives a state behind what the node had been told before the take: a commit its
 *   tail read ([Notice]), a duplicate a lookup found past the state it ran on, or its partition's invalidation, after
 *   which only a state taken since may be put back. A take before it was told is allowed: that is the window until the
 *   owner's tail reads the commit. A restart begins with an empty cache, so it forgets what the node was told.
 * - **I5** The answer a caller got matches the log: a commit names the stream the log holds; a duplicate names the
 *   request's commit; busy means nothing of that command committed; a refusal is not given for a request whose commit
 *   came before the caller sent it. Unknown, lost and injected failures say nothing, and are allowed.
 *
 * I3 and I6 (tails and checkpoints) and I7 (reserved keys) come with the simulation's tails, subscriptions and
 * reservations.
 */
object Checker {
    fun check(history: History): List<Violation> {
        val events = history.all
        val commits = events.filterIsInstance<Commit>()
        return onceEach(commits) + noIoDecideAfterCommit(events, commits) + noStaleTake(events) +
            answersMatchLog(events, commits)
    }

    private fun onceEach(commits: List<Commit>): List<Violation> =
        commits.groupBy { it.requestId }.filterValues { it.size > 1 }.map { (requestId, twice) ->
            Violation("I1", "request $requestId committed ${twice.size} times", twice)
        }

    private fun noIoDecideAfterCommit(events: List<Event>, commits: List<Commit>): List<Violation> {
        val committed = commits.associateBy { it.requestId }
        return events.filterIsInstance<IoDecide>().mapNotNull { decide ->
            val commit = committed[decide.requestId]?.takeIf { it.step < decide.step } ?: return@mapNotNull null
            Violation(
                "I2",
                "node ${decide.node} began an I/O decide of ${decide.requestId} on version ${decide.stateVersion} " +
                    "after the request committed at version ${commit.version}",
                listOf(commit, decide),
            )
        }
    }

    private fun noStaleTake(events: List<Event>): List<Violation> {
        val caches = Caches(events.filterIsInstance<Commit>().associate { it.aggregate to it.partition })
        events.forEach(caches::see)
        return caches.violations
    }

    /** What each node knows of each aggregate, followed event by event, and the takes that went behind it. */
    private class Caches(private val partitionOf: Map<String, Int>) {
        private val known = HashMap<Pair<Int, String>, CacheKnowledge>()
        private val ranOn = HashMap<String, Int>()
        private val aggregateOf = HashMap<String, String>()
        val violations = ArrayList<Violation>()

        private fun of(node: Int, aggregate: String) = known.getOrPut(node to aggregate) { CacheKnowledge() }

        fun see(event: Event) {
            when (event) {
                is Invoke -> aggregateOf[event.commandId] = event.aggregate
                is Exec -> ranOn[event.commandId] = event.node
                is Notice -> of(event.node, event.aggregate).told(event.version, event)
                is Answer -> answered(event)
                is Invalidate -> partitionOf.filterValues { it == event.partition }.keys
                    .forEach { of(event.node, it).invalidated(event) }
                is Fault -> if (event.kind == "restarted") known.keys.removeIf { it.first == event.node }
                is Take -> of(event.node, event.aggregate).take(event)?.let { violations += it }
                is Put -> of(event.node, event.aggregate).put()
                else -> Unit
            }
        }

        /** A duplicate found past the state taught the node that ran it where the aggregate is. */
        private fun answered(answer: Answer) {
            val duplicate = answer.outcome as? Outcome.Duplicate ?: return
            val node = ranOn[answer.commandId] ?: return
            of(node, aggregateOf.getValue(answer.commandId)).told(duplicate.version, answer)
        }
    }

    /**
     * What a node knows of one aggregate's place in the log, against which its cache's takes are checked. A node runs
     * an aggregate's commands one at a time in its lane, so each put belongs to the take before it.
     */
    private class CacheKnowledge {
        /** The highest version the node was told of, and the event that told it. */
        private var told: Pair<Int, Event>? = null

        /** The partition's invalidation no put has been taken after yet. */
        private var invalidation: Invalidate? = null
        private var takenSince = false

        fun told(version: Int, by: Event) {
            if (version > (told?.first ?: 0)) told = version to by
        }

        fun invalidated(by: Invalidate) {
            invalidation = by
            takenSince = false
        }

        fun take(take: Take): Violation? {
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

    private fun answersMatchLog(events: List<Event>, commits: List<Commit>): List<Violation> {
        val invokes = events.filterIsInstance<Invoke>().associateBy { it.commandId }
        val byCommand = commits.associateBy { it.commandId }
        val byRequest = commits.associateBy { it.requestId }
        return events.filterIsInstance<Answer>().mapNotNull { answer ->
            val own = byCommand[answer.commandId]
            val request = byRequest[answer.requestId]
            val wrong = when (val outcome = answer.outcome) {
                is Outcome.Committed -> (own == null || own.version != outcome.version).then(
                    "answered committed at ${outcome.version}, the log holds ${own?.version ?: "nothing"} of it",
                )
                is Outcome.Duplicate -> (request == null || request.version != outcome.version).then(
                    "answered a duplicate at ${outcome.version}, the log holds ${request?.version ?: "nothing"} " +
                        "of the request",
                )
                Outcome.Busy -> (own != null).then("answered busy, and it committed at ${own?.version}")
                Outcome.Rejected, Outcome.Unchanged, Outcome.Contended -> {
                    val sent = invokes.getValue(answer.commandId)
                    (request != null && request.step < sent.step).then(
                        "answered ${outcome::class.simpleName} for a request committed at ${request?.version} " +
                            "before it was sent",
                    )
                }
                else -> null
            } ?: return@mapNotNull null
            Violation(
                "I5",
                "${answer.commandId} (${answer.requestId}) $wrong",
                listOfNotNull(invokes[answer.commandId], request, own, answer).distinct(),
            )
        }
    }

    private fun Boolean.then(message: String): String? = if (this) message else null
}
