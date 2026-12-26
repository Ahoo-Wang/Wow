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

package me.ahoo.wow.http.read

import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.access.ScopeAccess
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.read.MinVersionNotReachedException
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.http.EntityTags
import me.ahoo.wow.http.HttpJson
import me.ahoo.wow.http.WowPaths
import me.ahoo.wow.http.caller.Authenticator
import me.ahoo.wow.http.command.CommandHandler
import me.ahoo.wow.http.command.RequestHeaders
import me.ahoo.wow.http.entityTag
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.ProblemException
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.http.revealedFor
import me.ahoo.wow.http.vouchedFor
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.admission.QueryTargets
import me.ahoo.wow.query.engine.ReadFacade
import me.ahoo.wow.query.error.QueryError
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.state.InvalidStateReadException
import me.ahoo.wow.query.state.StateNotFoundException
import me.ahoo.wow.query.state.StateNotFoundException.Reason
import me.ahoo.wow.query.state.StateRead
import me.ahoo.wow.runtime.state.CommitView
import me.ahoo.wow.runtime.state.StateHistoryIncompleteException
import me.ahoo.wow.runtime.state.StateReads
import me.ahoo.wow.runtime.state.StateReplayLimitException
import me.ahoo.wow.spi.json.query.SnapshotFields
import me.ahoo.wow.spi.json.query.toRecord
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.buildAndAwait
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.time.format.DateTimeParseException

/**
 * The state reads of the public port, over the node's [StateReads] (`:runtime`):
 *
 * - `GET /{context}/{aggregate}/{id}/state`, `?version=` and `?at=` ([handle]): the snapshot [reads] give, as the
 *   record a snapshot query answers, with
 *   `ETag: "<version>-<digest>"` ([EntityTags]), the digest a hash of the body as the caller reads it, so a state
 *   whose version stays while what is read of it changes (a state revision rebuilt; an upcaster; the
 *   masks) is tagged anew; 304 when `If-None-Match` names that tag. The latest state is the snapshot, else, before the
 *   aggregate's first snapshot or with its snapshots off, its log replayed, each read alike. `?at=` takes an ISO-8601
 *   instant (an offset is read as the instant it names, `+` written `%2B`) and reads the state after the last commit
 *   at or before it. `?minVersion=` (read your writes) reads the latest state at that version or later, a lagging
 *   snapshot caught up with the log, by the read facade's one rule, which the node's in-process `QueryApi` follows too
 *   ([ReadFacade.reached]): the caller is checked on the latest state first; one that hides the aggregate from it and
 *   is a snapshot below the version is caught up with the log once, without waiting, and the caller checked on the
 *   state reached, else it is 404 at once, a catch-up past the bound included; a caller who may see a state below the
 *   version waits for it, and is checked on the state the wait ends at, which below the version is 409
 *   `wow.query.min-version-not-reached`, the problem's `version` that state's, with `Retry-After`. An aggregate with
 *   no commit yet is waited for by every caller, so the time a 404 takes tells a missing aggregate from a hidden one.
 *   It reads no version or time besides (400).
 *
 *   Of an aggregate whose id is its owner's, `GET /{context}/{aggregate}/state` (and `…/state/trace`) reads the
 *   caller's own, its id the owner of the scope it reads in; a caller with no owner names the id (400
 *   `wow.query.malformed` without; 401 `wow.auth.unauthenticated` for an unauthenticated caller).
 * - `GET /{context}/{aggregate}/{id}/state/trace?from=&to=&limit=` ([trace]): `{"ref", "commits", "next"}`, the commits
 *   from version `from` (default 1) up to `to` (default the last), at most `limit` of them (default
 *   [DEFAULT_TRACE_LIMIT], at most [MAX_TRACE_LIMIT]: replaying is not free), each with its events and the state after
 *   it, and `next`, the next page's `from` version or null at the end of the trace (the head, or `to` when earlier).
 *   For a visible aggregate, a `from` past its head answers 200 with `commits: []` and `next: null`, rather than the
 *   404 `wow.aggregate.not-found` of a missing or hidden aggregate.
 *
 * A read that replays the log (a state at a version or a time, a trace, the latest state before the first snapshot or
 * with snapshots off, the catch-up of a minimum version or of a history read) runs under the replay gate of [reads],
 * the query bulkhead of the aggregate's log store (429 `wow.query.busy` when it is full), and replays a bounded number
 * of commits: a state further away is 400 `wow.query.invalid` with the violation `REPLAY_TOO_LONG` on the parameter
 * that asks for it. Before it replays anything else, the caller is checked: a read of the latest state on that state,
 * which is the log replayed only before the aggregate's first snapshot or with its snapshots off, and, for a
 * `?minVersion=` read of a snapshot below that version, one bounded catch-up of it that does not wait (above); a read
 * of the history on the aggregate at its log's head (below), one bounded catch-up of its snapshot. A caller who may not
 * see the aggregate makes the log be read no further. Two cases answer every caller before any is checked: an
 * aggregate with no snapshot whose log is longer than the bound (400 on the parameter of the read, #7661), and one
 * whose log lost a version or holds one twice (500 `wow.aggregate.history-incomplete`).
 *
 * The ref's tenant and the scope read in are what [targets] decide, as for a query: the caller's, or
 * the ones `Wow-Scope` names for a caller that may act across scopes or a target the service reserves, which in another
 * tenant than the caller's opens only an aggregate its owner restricts for the caller: none of an aggregate of its
 * tenant, and a governed one only when its policy requires that owner (403 `wow.auth.forbidden` for another, #8454,
 * #8499; a node without the query engine reads no policy, and holds its state reads to the default rule), unless
 * the aggregate type's tenant is fixed: then it is that tenant, and a `Wow-Scope` that names another
 * is 400 `wow.query.malformed`, as on the query routes. Whatever the caller may not see is 404 `wow.aggregate.not-found`, as a missing state is:
 * a state outside the caller's scope (an owner or a space it names and the state does not have, or a state with an
 * owner when it names none and does not reach its whole tenant, [ScopeAccess]; the caller's owner is not checked for an
 * aggregate of its tenant, as [targets] say ([QueryTargets.ownershipOf], the one
 * answer their reserved targets' rule reads too), and neither is checked for one
 * an access policy of its own governs, whose policy decides them), and one the
 * snapshot queries of its type hide from the caller (its access policy, the application's query policies). A state
 * at a version or a time, and a trace, are the aggregate's history, which is read as the aggregate is now, by the read
 * facade's one rule of a history read ([ReadFacade.current]): the caller is checked on the aggregate at its log's head,
 * its latest state caught up with the log once, without waiting, whatever a lagging snapshot shows and whatever the
 * history recorded; a catch-up longer than the bound (a snapshot that lags its log by more, or that no longer fits the
 * model, from version 1) is 404 for a caller the latest state hides, and 400 `REPLAY_TOO_LONG` on no parameter for one
 * it shows ([laggingSnapshot]). No version after that head is answered: a trace ends at it, a version after it is 404,
 * and a time after it is answered the head itself, read nothing again. Only the audit learns why. Every state,
 * and every event of a trace, is masked as the snapshot queries mask a state, for every caller alike:
 * both through the [ReadFacade] of `:query`, the one read path of every entry, which observes and
 * audits each read as a query of type `STATE` or `TRACE`. A deleted aggregate's state is read as
 * any other, `deleted` set. A query parameter that cannot be read, or is out of range, is 400 `wow.query.invalid`
 * with a violation naming it: a number is ASCII digits with no sign or leading zero, and a parameter the route does
 * not take, or one given twice, is refused, never ignored ([checkParameters]). A blank id is 400 `wow.query.malformed`.
 */
internal class StateHandler(
    private val reads: StateReads,
    private val authenticator: Authenticator,
    private val headers: RequestHeaders,
    private val statuses: ErrorStatuses,
    private val targets: QueryTargets,
    private val queries: HttpQueries = HttpQueries.NONE,
    masks: PayloadMasks = PayloadMasks.NONE,
) {
    /**
     * The one read path of the state reads: the query engine's, else over [queries] and [masks], checking its callers
     * against the same read side's rules as [targets] (the service's reserved targets among them).
     */
    private val facade: ReadFacade = queries.reads ?: ReadFacade(queries::visibility, masks, targets = targets)

    /** [reads] as the read facade reads a minimum version from, as the in-process `QueryApi` does. */
    private val states = CommittedStateReads(latestTooLong = null) { reads }

    /** [reads] as the read facade reads the aggregate at its log's head from, for a read of its history. */
    private val heads = CommittedStateReads(tooLong = ::laggingSnapshot, latestTooLong = null) { reads }

    suspend fun handle(request: ServerRequest, type: AggregateType): ServerResponse {
        val reader = reader(request, type, STATE_PARAMETERS)
        val what = when {
            request.queryParam(WowPaths.VERSION).isPresent -> StateRead.VERSION
            request.queryParam(WowPaths.AT).isPresent -> StateRead.AT
            else -> StateRead.LATEST
        }
        val (view, state) = answering(type) {
            facade.observed(type, what, reader.caller) {
                val asked = asked(request, type)
                replaying(asked.parameter) {
                    when {
                        what != StateRead.LATEST -> {
                            // The caller is checked on the aggregate at its log's head before its history is
                            // replayed: the history is read as the aggregate is now, and no further than that head.
                            val head = reader.current()
                            reader.history(head) { asked.history(reads, reader.ref, head.first.version) }
                        }

                        asked.minVersion != null -> reader.reached(asked.minVersion)
                        else -> reader.visible { reads.latest(reader.ref) }
                    }
                }
            }
        }
        // The snapshot record's shape, as a snapshot query answers it.
        val body = HttpJson.write(view.toRecord().set(SnapshotFields.STATE, state))
        val tag = EntityTags.state(view.version, body)
        val notModified = request.headers().header(HttpHeaders.IF_NONE_MATCH)
            .mapNotNull(EntityTags::parse).any { EntityTags.matchesWeakly(it, tag) }
        if (notModified) {
            return ServerResponse.status(NOT_MODIFIED).entityTag(tag).buildAndAwait()
        }
        return ServerResponse.ok().entityTag(tag).contentType(MediaType.APPLICATION_JSON).bodyValueAndAwait(body)
    }

    suspend fun trace(request: ServerRequest, type: AggregateType): ServerResponse {
        val reader = reader(request, type, TRACE_PARAMETERS)
        val ref = reader.ref
        val (masked, next) = answering(type) {
            facade.observed(type, StateRead.TRACE, reader.caller, rows = { it.first.size.toLong() }) {
                val observed = this
                val from = request.number(WowPaths.FROM, min = 1) ?: 1
                val to = request.number(WowPaths.TO, min = from) ?: Int.MAX_VALUE
                val limit = request.number(WowPaths.LIMIT, min = 1, max = MAX_TRACE_LIMIT) ?: DEFAULT_TRACE_LIMIT
                val (head, last, commits) = replaying(WowPaths.FROM) {
                    // The caller is checked on the aggregate at its log's head before its log is replayed: the history
                    // is read as the aggregate is now, and no further than that head.
                    val (head, _) = reader.current()
                    val last = minOf(to, head.version)
                    val commits = if (from > last) emptyList() else reads.trace(ref, from, last, limit)
                    Triple(head, last, commits)
                }
                val masked = commits.map { commit ->
                    commit.toRecord(
                        ref = ref,
                        state = facade.history(reader.caller, commit.committed(ref, head)),
                        events = commit.events.map {
                            it.copy(body = observed.event(type, it.name, it.revision, it.body))
                        },
                    )
                }
                val next = commits.lastOrNull()?.version?.takeIf { it < last }?.let { it + 1 }
                masked to next
            }
        }
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
            .bodyValueAndAwait(HttpJson.write(mapOf("ref" to ref, "commits" to masked, "next" to next)))
    }

    /**
     * Authenticates and negotiates [request], whose query parameters are among [parameters]: the scope the caller
     * reads in, the ref it reads, and its query caller.
     */
    private suspend fun reader(request: ServerRequest, type: AggregateType, parameters: Set<String>): Reader {
        val caller = authenticator.authenticate(request)
        answering(type) { checkParameters(request, parameters) }
        val target = headers.target(request)
        val queryCaller = answering(type) { targets.of(QueryModelRef.Snapshot(type), caller, target) }
            .revealedFor(request).vouchedFor(request)
        val acting = checkNotNull(queryCaller.caller)
        // An aggregate's own access policy decides its owner and space, as its snapshot queries' policy does.
        val rule = queries.access.defaultRuleOf(type, targets.ownershipOf(type), acting)
        val tenant = acting.tenantId
        // By no id, the caller's own aggregate of a type whose id is its owner's.
        val id = request.pathVariables()[CommandHandler.ID] ?: acting.scope.ownerId ?: throw ProblemException(
            if (acting.subject == null) {
                statuses.problemOf(FrameworkCodes.AUTH_UNAUTHENTICATED, "An unauthenticated caller has no ${type.name}.")
            } else {
                statuses.problemOf(
                    FrameworkCodes.QUERY_MALFORMED,
                    "This caller has no owner; address the ${type.name} by its id.",
                )
            },
        )
        if (id.isBlank()) {
            throw problem(FrameworkCodes.QUERY_MALFORMED, "A ${type.name} is read by an id that is not blank.", type)
        }
        return Reader(rule, type.ref(tenant, id), queryCaller)
    }

    /**
     * Who reads which state: the default rule it is held to ([rule], a command's too, [ScopeAccess]), the [ref] it reads
     * and the [caller] its queries are admitted as.
     */
    private inner class Reader(val rule: AccessPredicate, val ref: AggregateRef, val caller: QueryCaller) {
        /**
         * The state [load] reads, as [caller] sees it: [StateNotFoundException] when there is none, when its owner and
         * space are not those [rule] admits or when the query policies of its type hide it, each answered alike.
         */
        suspend fun visible(load: suspend () -> Snapshot<JsonNode>?): Pair<Snapshot<JsonNode>, JsonNode> =
            when (val read = facade.read(caller, load, { it }) { checkScope(it.scope) }) {
                is ReadFacade.Read.Visible -> read.view to read.state
                ReadFacade.Read.Missing -> throw StateNotFoundException(ref, Reason.MISSING)
                ReadFacade.Read.Hidden -> throw StateNotFoundException(ref, Reason.HIDDEN)
            }

        /**
         * The aggregate at its log's head as [caller] sees it, by the read facade's rule of a read of its history
         * ([ReadFacade.current]), its tree masked for [caller]; a catch-up longer than the state reads replay is
         * [laggingSnapshot].
         */
        suspend fun current(): Pair<Snapshot<JsonNode>, JsonNode> =
            facade.current(caller, ref, heads) { checkScope(it.scope) }.let { it.view to it.state }

        /**
         * The state [load] reads of the history of the aggregate whose [head] [current] let [caller] see, masked as its
         * latest state is: [StateNotFoundException] when there is none. A state past that head (a time read after a
         * commit that landed since the check) is the head itself, which the caller was checked on: nothing is read
         * again.
         */
        suspend fun history(
            head: Pair<Snapshot<JsonNode>, JsonNode>,
            load: suspend () -> Snapshot<JsonNode>?,
        ): Pair<Snapshot<JsonNode>, JsonNode> {
            val state = load() ?: throw StateNotFoundException(ref, Reason.MISSING)
            if (state.version > head.first.version) return head
            return state to facade.history(caller, state)
        }

        /**
         * The latest state at [minVersion] or later, as [caller] sees it, by the read facade's rule of a minimum version
         * ([ReadFacade.reached]); a state it may see that stays below [minVersion] through the wait is
         * [MinVersionNotReachedException], which [answering] answers 409 with that state's version.
         */
        suspend fun reached(minVersion: Int): Pair<Snapshot<JsonNode>, JsonNode> =
            facade.reached(caller, ref, minVersion, states) { checkScope(it.scope) }.let { it.view to it.state }

        fun checkScope(state: Scope) {
            if (!ScopeAccess.allows(rule, state)) {
                throw StateNotFoundException(ref, Reason.OUT_OF_SCOPE)
            }
        }
    }

    /**
     * What a state read asks for: the [version] or the instant [at] it reads, else the latest state, at [minVersion]
     * or later when it names one.
     */
    private class Asked(val version: Int?, val at: Instant?, val minVersion: Int? = null) {
        /** The query parameter that asks for a replay, or `""` for the latest state without a minimum version. */
        val parameter: String
            get() = when {
                version != null -> WowPaths.VERSION
                at != null -> WowPaths.AT
                minVersion != null -> WowPaths.MIN_VERSION
                else -> ""
            }

        /**
         * The state of [ref]'s history asked for: at [version], none past the version [head] its caller was checked on,
         * which was not committed then; else as of the instant [at].
         */
        suspend fun history(reads: StateReads, ref: AggregateRef, head: Int): Snapshot<JsonNode>? {
            if (version != null) return if (version > head) null else reads.at(ref, version)
            return reads.at(ref, checkNotNull(at) { "A read of the history asks for a version or a time." })
        }
    }

    /** What [request] asks for: the latest state, the one at `?version=` or the one as of `?at=`. */
    private fun asked(request: ServerRequest, type: AggregateType): Asked {
        val version = request.number(WowPaths.VERSION, min = 1)
        val at = request.instant(WowPaths.AT)
        val minVersion = request.number(WowPaths.MIN_VERSION, min = 1)
        if (version != null && at != null) {
            throw InvalidStateReadException(
                "A state of $type is read at a version or at a time, not both.",
                QueryErrorCodes.INVALID_REQUEST,
                WowPaths.AT,
            )
        }
        if (minVersion != null && (version != null || at != null)) {
            throw InvalidStateReadException(
                "A minimum version reads the latest state of $type, not one at a version or a time.",
                QueryErrorCodes.INVALID_REQUEST,
                WowPaths.MIN_VERSION,
            )
        }
        return Asked(version, at, minVersion)
    }

    /**
     * [read]'s result; a read whose replay is longer than the state reads replay is the client's request asking too
     * much on [parameter], and one whose log lost a version or holds one twice is `wow.aggregate.history-incomplete`.
     */
    private suspend inline fun <T> replaying(parameter: String, read: () -> T): T = try {
        read()
    } catch (tooLong: StateReplayLimitException) {
        throw CommittedStateReads.replayTooLong(tooLong.limit, parameter)
    } catch (broken: StateHistoryIncompleteException) {
        throw CommittedStateReads.historyIncomplete(broken)
    }

    /**
     * What [read] answers; a state the caller may not see is 404 with nothing of why, a state below the minimum version
     * asked for is 409 with its version, and a query error (a policy that refuses the caller, a parameter the request
     * got wrong, a bulkhead that is full) is that query error's problem, with its violations, as on the query routes.
     * Each is mapped here, once the observed read has ended, so that the query log sees the read's own failure.
     */
    // QueryError is an interface of the query exceptions, which a catch cannot name: anything else propagates.
    @Suppress("TooGenericExceptionCaught", "InstanceOfCheckForException")
    private suspend inline fun <T> answering(type: AggregateType, read: () -> T): T = try {
        read()
    } catch (notFound: StateNotFoundException) {
        throw problem(notFound.errorCode, notFound.message!!, type)
    } catch (behind: MinVersionNotReachedException) {
        throw ProblemException(
            statuses.problemOf(FrameworkCodes.QUERY_MIN_VERSION_NOT_REACHED, behind.message!!, type.context)
                .copyWith(version = behind.version),
        )
    } catch (refused: Exception) {
        if (refused !is QueryError) throw refused
        val problem = statuses.problemOf(refused.errorCode, refused.message, type.context).copyWith(
            violations = refused.violations,
        )
        throw ProblemException(problem)
    }

    private fun problem(code: String, detail: String, type: AggregateType) =
        ProblemException(statuses.problemOf(code, detail, type.context))

    companion object {
        /** The commits a trace holds when the request names no `limit`. */
        const val DEFAULT_TRACE_LIMIT = 100

        /** The most commits a trace holds: a larger `limit` is 400. */
        const val MAX_TRACE_LIMIT = 1000

        private const val NOT_MODIFIED = 304

        /** The query parameters of a state read: any other is refused. */
        private val STATE_PARAMETERS = setOf(WowPaths.VERSION, WowPaths.AT, WowPaths.MIN_VERSION)

        /** The query parameters of a trace: any other is refused. */
        private val TRACE_PARAMETERS = setOf(WowPaths.FROM, WowPaths.TO, WowPaths.LIMIT)

        /**
         * The refusal of a read of the history whose check at the log's head would replay more than [limit] commits:
         * its snapshot lags its log by more, or no longer fits the model and is caught up from version 1. No parameter
         * of the request causes it, so the violation names none.
         */
        private fun laggingSnapshot(limit: Int) = InvalidStateReadException(
            "Checking the caller on the aggregate at its log's head replays more than $limit commits, more than a " +
                "state read replays: its snapshot lags its log, or no longer fits its model, by that much. Its " +
                "history is read once the snapshot has caught up or been rebuilt.",
            QueryErrorCodes.REPLAY_TOO_LONG,
            "",
        )

        /** A whole number as a parameter writes it: ASCII digits, no sign, no leading zero. */
        private val DIGITS = Regex("0|[1-9][0-9]*")

        /**
         * Refuses a query parameter of [request] that is not one of [parameters], a typo read as no parameter, or one
         * given twice, of which no value is the one read.
         */
        private fun checkParameters(request: ServerRequest, parameters: Set<String>) {
            request.queryParams().forEach { (name, values) ->
                val refusal = when {
                    name !in parameters ->
                        "'$name' is no parameter of this read; it takes ${parameters.joinToString { "'$it'" }}."

                    values.size > 1 -> "'$name' is given ${values.size} times; it is given once."
                    else -> return@forEach
                }
                throw InvalidStateReadException(refusal, QueryErrorCodes.INVALID_REQUEST, name)
            }
        }

        /**
         * This commit of a trace of [ref] as its snapshot after it, for its policies to read: its first commit's time
         * and operator are the [latest] snapshot's, and a trace reads no schedules.
         */
        private fun CommitView.committed(ref: AggregateRef, latest: Snapshot<JsonNode>) = Snapshot.of(
            ref = ref,
            version = version,
            scope = scope,
            access = access,
            deleted = deleted,
            operator = operator,
            firstEventTime = latest.firstEventTime,
            lastEventTime = commitTime,
            state = state,
            firstOperator = latest.firstOperator,
        )

        /** The ISO-8601 instant of query parameter [name]; null when the request has none. */
        private fun ServerRequest.instant(name: String): Instant? {
            val value = queryParam(name).orElse(null) ?: return null
            return try {
                Instant.parse(value)
            } catch (_: DateTimeParseException) {
                throw InvalidStateReadException(
                    "'$name' is an ISO-8601 instant: '$value'.",
                    QueryErrorCodes.INVALID_VALUE,
                    name,
                )
            }
        }

        /** The whole number of query parameter [name], from [min] up to [max]; null when the request has none. */
        private fun ServerRequest.number(name: String, min: Int, max: Int = Int.MAX_VALUE): Int? {
            val value = queryParam(name).orElse(null) ?: return null
            val range = if (max == Int.MAX_VALUE) "from $min" else "from $min to $max"
            val number = value.takeIf(DIGITS::matches)?.toIntOrNull()
            return number?.takeIf { it in min..max } ?: throw InvalidStateReadException(
                "'$name' is a whole number $range: '$value'.",
                QueryErrorCodes.INVALID_VALUE,
                name,
            )
        }
    }
}
