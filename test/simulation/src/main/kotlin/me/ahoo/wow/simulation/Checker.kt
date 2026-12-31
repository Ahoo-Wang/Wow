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
 * each is recorded at the step its entry became visible. What a node could know of the log is what its reads saw: a
 * read ([Read]) is recorded at the step the store served it, and the answer reaches the node later.
 *
 * - **I1** The log's keys hold: a request id is committed at most once, and an aggregate's version at most once.
 * - **I2** A decide that does I/O does not begin for a request committed before what its execution last saw: the last
 *   read of the aggregate on its node's lane before the decide, or the execution's start when it read nothing since.
 *   Two decides of one request that both saw the log before its commit are allowed: two nodes may decide it at once,
 *   and its key lets one commit; so is one whose lookup was served before the commit and answered after it.
 * - **I3** Every raw tail delivers every entry committed after its start once, in order, each aggregate's versions in
 *   order, and never starts past a sequence that commits after it opened ([TailChecks]).
 * - **I4** A node's state cache never gives a state behind what that run of the node ([Writer]: the node and its
 *   incarnation) had been told before the take ([CacheChecks]).
 * - **I5** The answer a caller got matches the log:
 *   - a commit names the stream the log holds of the command, a duplicate the request's commit; either was committed
 *     before the answer, for the request and on the aggregate the caller sent, whose invocation the history holds;
 *   - busy, not due, an injected failure, a refusal, an unchanged or a contended answer means nothing of that command
 *     committed: an execution fails only where nothing was written, and is answered unknown where the log did not tell;
 *   - a refusal, an unchanged or a contended answer is not given for a request whose commit came before the caller
 *     sent it;
 *   - a refusal is not decided on a state the log had moved past by what its execution had seen of the state when it
 *     decided (its last read of the aggregate's entries, or its start; a lookup of a request says nothing of the
 *     state, #8521): a refusal decided again after a check is judged by its last decision;
 *   - unknown and lost say nothing, and are allowed.
 *
 * I0 (a failure nothing injected) is [SimRun]'s. I6 (checkpoints) and I7 (reserved keys) come with the simulation's
 * subscriptions and reservations.
 */
object Checker {
    fun check(history: History): List<Violation> {
        val events = history.all
        val commits = events.filterIsInstance<Commit>()
        val runs = Runs(events)
        return onceEach(commits) + noIoDecideAfterCommit(events, commits, runs) + TailChecks.check(events) +
            CacheChecks.check(events) + answersMatchLog(events, commits, runs)
    }

    private fun onceEach(commits: List<Commit>): List<Violation> =
        commits.groupBy { it.requestId }.filterValues { it.size > 1 }.map { (requestId, twice) ->
            Violation("I1", "request $requestId committed ${twice.size} times", twice)
        } + commits.groupBy { it.aggregate to it.version }.filterValues { it.size > 1 }.map { (version, twice) ->
            Violation("I1", "${version.first} at version ${version.second} committed ${twice.size} times", twice)
        }

    private fun noIoDecideAfterCommit(events: List<Event>, commits: List<Commit>, runs: Runs): List<Violation> {
        val committed = commits.associateBy { it.requestId }
        return events.filterIsInstance<IoDecide>().mapNotNull { decide ->
            val commit = committed[decide.requestId] ?: return@mapNotNull null
            val saw = runs.lastSeen(decide.commandId, decide.aggregate, decide.step, lookups = true)
            if (commit.step >= saw.step) return@mapNotNull null
            Violation(
                "I2",
                "node ${decide.node} began an I/O decide of ${decide.requestId} on version ${decide.stateVersion} " +
                    "after the request committed at version ${commit.version}",
                listOf(commit, saw, decide).distinct(),
            )
        }
    }

    private fun answersMatchLog(events: List<Event>, commits: List<Commit>, runs: Runs): List<Violation> {
        val answers = Answers(events, commits, runs)
        return events.filterIsInstance<Answer>().mapNotNull(answers::wrongOf)
    }

    /** What each answer is checked against: the command's own commit, its request's, its invocation and decision. */
    private class Answers(events: List<Event>, private val commits: List<Commit>, private val runs: Runs) {
        private val invokes = events.filterIsInstance<Invoke>().associateBy { it.commandId }
        private val byCommand = commits.associateBy { it.commandId }
        private val byRequest = commits.associateBy { it.requestId }

        // The last decision of each command: one decided again, after a check, is judged by it.
        private val decisions = events.filterIsInstance<Decided>().associateBy { it.commandId }

        fun wrongOf(answer: Answer): Violation? {
            val own = byCommand[answer.commandId]
            val request = byRequest[answer.requestId]
            val wrong = when (val outcome = answer.outcome) {
                is Outcome.Committed -> misnamed(answer, outcome.version, own, "of it")
                    ?.let { "answered committed at ${outcome.version}, $it" }
                is Outcome.Duplicate -> misnamed(answer, outcome.version, request, "of the request")
                    ?.let { "answered a duplicate at ${outcome.version}, $it" }
                Outcome.Busy, Outcome.NotDue, is Outcome.Failed -> (own != null).then(
                    "answered ${outcome::class.simpleName}, and it committed at ${own?.version}",
                )
                Outcome.Rejected, Outcome.Unchanged, Outcome.Contended -> notCommitted(answer, outcome, own, request)
                else -> null
            } ?: return null
            return Violation(
                "I5",
                "${answer.commandId} (${answer.requestId}) $wrong",
                listOfNotNull(invokes[answer.commandId], request, own, decisions[answer.commandId], answer).distinct(),
            )
        }

        /**
         * Why [answer] does not tell of [commit], the one the log holds [of] what it names, at [version]; null when it
         * does. The history holds the commits after the answer as well, which no answer can tell of.
         */
        private fun misnamed(answer: Answer, version: Int, commit: Commit?, of: String): String? {
            val sent = invokes[answer.commandId]
            return when {
                commit?.version != version -> "the log holds ${commit?.version ?: "nothing"} $of"
                commit.step >= answer.step ->
                    "which the log committed at step ${commit.step}, after the answer at step ${answer.step}"
                commit.requestId != answer.requestId -> "which the log holds of the request ${commit.requestId}"
                sent == null -> "without a recorded invocation"
                sent.requestId != answer.requestId -> "though its caller sent the request ${sent.requestId}"
                sent.aggregate != commit.aggregate ->
                    "which the log holds of ${commit.aggregate}, though its caller sent it to ${sent.aggregate}"
                else -> null
            }
        }

        /** What is wrong with [outcome], an answer that says nothing of the command committed; null when nothing. */
        private fun notCommitted(answer: Answer, outcome: Outcome, own: Commit?, request: Commit?): String? {
            val sent = invokes.getValue(answer.commandId)
            val name = outcome::class.simpleName
            return when {
                own != null -> "answered $name, and it committed at ${own.version}"
                request != null && request.step < sent.step ->
                    "answered $name for a request committed at ${request.version} before it was sent"
                outcome == Outcome.Rejected -> decisions[answer.commandId]?.let { stale(it, commits, runs) }
                else -> null
            }
        }
    }

    /**
     * Why the refusal last decided by [decided] was decided on a state the log had moved past by what its execution had
     * seen of the state when it decided; null when it was not. A lookup of the request is not counted: it tells whether
     * the request committed, not where the aggregate is, and the kernel trusts it only for the states loaded before it.
     */
    private fun stale(decided: Decided, commits: List<Commit>, runs: Runs): String? {
        val saw = runs.lastSeen(decided.commandId, decided.aggregate, decided.step, lookups = false)
        val past = commits.firstOrNull { commit ->
            commit.aggregate == decided.aggregate && commit.version > decided.stateVersion && commit.step < saw.step
        } ?: return null
        return "answered a refusal decided on version ${decided.stateVersion}, though the log held version " +
            "${past.version} (step ${past.step}) before what its execution had seen (step ${saw.step})"
    }

    private fun Boolean.then(message: String): String? = if (this) message else null
}

/** Each execution's start ([Exec]), and the reads ([Read]) each run of a node made of each aggregate. */
internal class Runs(events: List<Event>) {
    private val starts = events.filterIsInstance<Exec>().associateBy { it.commandId }
    private val reads = events.filterIsInstance<Read>().groupBy { Triple(it.node, it.incarnation, it.aggregate) }

    /**
     * What the execution of [commandId] last saw of [aggregate] before [step]: the last read of it on its node's lane,
     * a lookup of a request ([LOOKUP]) counted only with [lookups], or the execution's start when it read nothing since.
     * A node runs an aggregate's commands one at a time in its lane, so a read on the lane after the start is this
     * execution's, or its batch's.
     */
    fun lastSeen(commandId: String, aggregate: String, step: Long, lookups: Boolean): Event {
        val start = starts.getValue(commandId)
        val read = reads[Triple(start.node, start.incarnation, aggregate)].orEmpty()
            .lastOrNull { it.step < step && (lookups || it.name != LOOKUP) }
        return if (read != null && read.step > start.step) read else start
    }

    private companion object {
        /** The read that looks a request up: it finds the request's commit, or nothing, and reads no state. */
        const val LOOKUP = "findByRequestId"
    }
}
