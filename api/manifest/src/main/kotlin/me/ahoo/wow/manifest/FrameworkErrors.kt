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

package me.ahoo.wow.manifest

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import kotlin.time.Duration.Companion.seconds

/**
 * The HTTP status, description and retry of each of the framework's error codes ([FrameworkCodes]): the one table the
 * Manifest's top-level `errors` ([Manifest.errors]) and the edge's problem+json answers both read.
 *
 * The query codes are answered by the query routes (`POST /{context}/{aggregate}/{model}/query`).
 *
 * The call code ([FrameworkCodes.CALL_COMMAND_FORBIDDEN]) is answered by the internal port alone, to a service's
 * synchronous call.
 *
 * This table is the framework's codes as the JSON contract states them, keyed by `wow-api`'s [FrameworkCodes], the codes
 * the modules produce; a test of this module checks that it names each of them once. A domain rejection's code is not
 * here: it is answered with [DOMAIN_REJECTION_STATUS] unless the host configures another status for it.
 *
 * The TypeScript client's code table (`@ahoo-wang/wow-client`, `FrameworkErrorCodes`) is checked against this one
 * through the snapshot `framework-errors.json` of this module's tests: changing a code or a status here
 * changes that snapshot, and the client's test fails until its table follows.
 */
object FrameworkErrors {
    /** The status of a domain rejection, a code the domain chose, unless the host configures another for the code. */
    const val DOMAIN_REJECTION_STATUS: Int = 422

    /** The status of [FrameworkCodes.AGGREGATE_VERSION_MISMATCH] when the request carried `If-Match`. */
    const val PRECONDITION_FAILED_STATUS: Int = 412

    /**
     * The `Retry-After` of every framework code a retry may get past: a store restarting or failing over, a busy lane or
     * a closing node is back within seconds, and a client that waits a second spreads its retries rather than repeating
     * them at once.
     */
    @InternalWowApi
    const val RETRY_AFTER_SECONDS: Int = 1

    /**
     * How often a client sends a request at most, the first time included, by default, when a retry may get past its
     * error: the Kotlin client's `RetryPolicy.DEFAULT` and the TypeScript client's resumes alike.
     */
    @InternalWowApi
    const val RETRY_ATTEMPTS: Int = 5

    /** The wait before a client's first retry without a `Retry-After`, doubled at each attempt, by default. */
    @InternalWowApi
    const val RETRY_BACKOFF_MILLIS: Int = 200

    /** The longest wait before a retry, by default: a backoff stops doubling there, a longer `Retry-After` fails. */
    @InternalWowApi
    const val RETRY_MAX_WAIT_SECONDS: Int = 5

    /** Every framework code, in the order of the status table, each with what a retry may do. */
    val ALL: List<ErrorManifest> = listOf(
        ErrorManifest(FrameworkCodes.AUTH_UNAUTHENTICATED, 401, "The request carries no valid credentials."),
        ErrorManifest(
            FrameworkCodes.AUTH_FORBIDDEN,
            403,
            "The caller may not do what the request asks: send this command, call this route, or act or read across " +
                "scopes.",
        ),
        ErrorManifest(
            FrameworkCodes.AUTH_UNAVAILABLE,
            503,
            "CoSec could not decide whether the request may proceed; nothing was done, so it may be sent again. " +
                "Only CoSec's refusals carry it, when wow.cosec.problems is wow: their headers are CoSec's, which " +
                "sets no Retry-After on a 503, so the wait here is the catalog's default for a client, not a header.",
            retry = RetryAdvice.NEW_REQUEST,
            retryAfter = RETRY_AFTER_SECONDS,
        ),
        ErrorManifest(
            FrameworkCodes.AGGREGATE_FORBIDDEN,
            403,
            "The caller may read the aggregate but may not change it, or the command would create one outside the " +
                "caller's reach.",
        ),
        ErrorManifest(
            FrameworkCodes.REQUEST_MALFORMED,
            400,
            "A request header or parameter does not parse, or names what Wow does not take.",
        ),
        ErrorManifest(
            FrameworkCodes.REQUEST_INVALID,
            400,
            "A request to the application's own route failed validation; the problem lists the violations.",
        ),
        ErrorManifest(
            FrameworkCodes.REQUEST_RATE_LIMITED,
            429,
            "CoSec refused the request for a rate limit it spent; nothing was done, so it may be sent again after " +
                "the Retry-After CoSec sets. Written for CoSec's refusals when wow.cosec.problems is wow.",
            retry = RetryAdvice.NEW_REQUEST,
            retryAfter = RETRY_AFTER_SECONDS,
        ),
        ErrorManifest(FrameworkCodes.COMMAND_MALFORMED, 400, "The command body cannot be read as the command type."),
        ErrorManifest(
            FrameworkCodes.COMMAND_INVALID,
            400,
            "The command failed validation; the problem lists the violations.",
        ),
        ErrorManifest(
            FrameworkCodes.WAIT_INVALID,
            400,
            "The wait is not a chain the runtime can follow; the command was not run.",
        ),
        ErrorManifest(FrameworkCodes.COMMAND_UNHANDLED, 400, "The aggregate does not handle this command."),
        ErrorManifest(
            FrameworkCodes.AGGREGATE_NOT_FOUND,
            404,
            "The aggregate does not exist, or is outside the caller's reach.",
        ),
        ErrorManifest(FrameworkCodes.AGGREGATE_EXISTS, 409, "The aggregate already exists."),
        ErrorManifest(
            FrameworkCodes.AGGREGATE_VERSION_MISMATCH,
            409,
            "The aggregate is not at the expected version (412 when the request carried If-Match).",
        ),
        ErrorManifest(FrameworkCodes.COMMAND_REQUEST_ID_REUSED, 409, "The request id was used by another command."),
        ErrorManifest(
            FrameworkCodes.COMMAND_REQUEST_VOIDED,
            409,
            "The request was voided: its key reservation expired before it committed, and no attempt of it ever " +
                "commits; send the command again under a new request id.",
        ),
        ErrorManifest(
            FrameworkCodes.COMMAND_CONTENDED,
            409,
            "Concurrent writers kept winning the version; retrying with the same request id is safe.",
            retry = RetryAdvice.SAME_REQUEST,
            retryAfter = RETRY_AFTER_SECONDS,
        ),
        ErrorManifest(
            FrameworkCodes.AGGREGATE_DELETED,
            410,
            "The aggregate is deleted; only RestoreAggregate applies.",
        ),
        ErrorManifest(
            FrameworkCodes.AGGREGATE_HISTORY_INCOMPLETE,
            500,
            "The log lost a version of the aggregate, or holds one twice, and the command or state read needs it; " +
                "the problem names the aggregate and the version. A command committed nothing, and a retry fails " +
                "alike until the log is restored.",
        ),
        ErrorManifest(
            FrameworkCodes.COMMAND_BUSY,
            429,
            "The command was not taken: its aggregate has too many commands waiting, or the node too many in flight; " +
                "retry later.",
            retry = RetryAdvice.SAME_REQUEST,
            retryAfter = RETRY_AFTER_SECONDS,
        ),
        ErrorManifest(
            FrameworkCodes.COMMAND_UNKNOWN,
            503,
            "Whether the command committed is unknown, or only some of the instances of the sharded job it " +
                "addresses took it; retrying with the same request id is safe.",
            retry = RetryAdvice.SAME_REQUEST,
            retryAfter = RETRY_AFTER_SECONDS,
        ),
        ErrorManifest(
            FrameworkCodes.COMMAND_FAILED,
            500,
            "The command's handling failed with an unexpected error; it committed nothing, and a retry fails alike.",
        ),
        ErrorManifest(
            FrameworkCodes.COMMAND_DECIDE_TIMEOUT,
            504,
            "The command's decision did not finish in time (its bound, a store's or a query's time limit, or a call " +
                "it bounded), so it committed nothing; retrying with the same request id is safe, though what the " +
                "decision did outside the log may have been done.",
            retry = RetryAdvice.SAME_REQUEST,
            retryAfter = RETRY_AFTER_SECONDS,
        ),
        ErrorManifest(
            FrameworkCodes.COMMAND_REFUSED,
            409,
            "The command was refused (reserved framework code, relayed from a peer's CommandRejectedException); " +
                "domains reject with their own @ErrorCode, while check()/IllegalStateException fails the command " +
                "with wow.command.failed.",
        ),
        ErrorManifest(
            FrameworkCodes.COMMAND_UNDECLARED_EVENT,
            500,
            "The command's handling produced an event its decide function or after hooks do not declare, a " +
                "rejection's events held to the same declaration: a bug in the model, which the message names; it " +
                "committed nothing.",
        ),
        ErrorManifest(
            FrameworkCodes.NODE_CLOSING,
            503,
            "The node is shutting down; retry on another node.",
            retry = RetryAdvice.SAME_REQUEST,
            retryAfter = RETRY_AFTER_SECONDS
        ),
        ErrorManifest(
            FrameworkCodes.NODE_STANDBY,
            503,
            "The node is on standby until the cut-over: it serves reads only.",
            retry = RetryAdvice.SAME_REQUEST,
            retryAfter = RETRY_AFTER_SECONDS
        ),
        ErrorManifest(
            FrameworkCodes.NODE_STARTING,
            503,
            "The node is starting: it refuses commands until it is ready to join; retry on another node.",
            retry = RetryAdvice.SAME_REQUEST,
            retryAfter = RETRY_AFTER_SECONDS
        ),
        ErrorManifest(
            FrameworkCodes.STORAGE_UNAVAILABLE,
            503,
            "A store could not be reached or did not answer in time; retry later, a command with the same request id.",
            retry = RetryAdvice.SAME_REQUEST,
            retryAfter = RETRY_AFTER_SECONDS,
        ),
        ErrorManifest(
            FrameworkCodes.SCHEDULE_NOT_DUE,
            503,
            "A scheduled command arrived too long before its due time on this node's clock; it is sent again later.",
            retry = RetryAdvice.SAME_REQUEST,
            retryAfter = RETRY_AFTER_SECONDS,
        ),
        ErrorManifest(
            FrameworkCodes.SCHEDULE_JOB_INVALID,
            400,
            "The job command does not fit its job or instance: an unknown job, another scope, or an instance not enabled.",
        ),
        ErrorManifest(
            FrameworkCodes.LEDGER_STALE,
            409,
            "The action names a parking the entry no longer is: the aggregate was resolved and parked again since; " +
                "read the entry again before acting on it.",
        ),
        ErrorManifest(
            FrameworkCodes.SUBSCRIPTION_PARKED,
            500,
            "A subscription on the wait chain parked the aggregate; the wait cannot be reached until the aggregate is retried.",
        ),
        ErrorManifest(
            FrameworkCodes.WAIT_TIMEOUT,
            504,
            "The wait ran out of time; the command may have committed. The problem carries the last stage reached.",
            retry = RetryAdvice.SAME_REQUEST,
            retryAfter = RETRY_AFTER_SECONDS,
        ),
        ErrorManifest(
            FrameworkCodes.ROUTE_MALFORMED,
            400,
            "A service route's parameter or body cannot be read as its type, or the request gives a query parameter " +
                "the route does not declare, or one twice; the violation names the parameter.",
        ),
        ErrorManifest(
            FrameworkCodes.ROUTE_NOT_FOUND,
            404,
            "This node does not serve this reserved route on its internal port; retry on another node.",
            retry = RetryAdvice.SAME_REQUEST,
            retryAfter = RETRY_AFTER_SECONDS,
        ),
        ErrorManifest(FrameworkCodes.QUERY_MALFORMED, 400, "The query body cannot be read as a query."),
        ErrorManifest(
            FrameworkCodes.QUERY_INVALID,
            400,
            "The query failed admission; the problem lists the violations, each with its code (unknown-field, ...).",
        ),
        ErrorManifest(FrameworkCodes.QUERY_FAILED, 500, "The query backend failed to run the query."),
        ErrorManifest(
            FrameworkCodes.QUERY_NOT_FOUND,
            404,
            "A single query matched no record: a query result, not a statement that an aggregate does not exist.",
        ),
        ErrorManifest(FrameworkCodes.QUERY_DATASET_NOT_FOUND, 404, "No dataset of that name is served to the caller."),
        ErrorManifest(
            FrameworkCodes.QUERY_TOO_MANY_GROUPS,
            400,
            "An aggregation that does not name both a sort and a limit has more groups than its limit, 100 by " +
                "default; name both for a top-N, or raise the limit.",
        ),
        ErrorManifest(
            FrameworkCodes.QUERY_OUT_OF_RANGE,
            400,
            "A computed value went beyond a double's range on this backend; narrow the operands, or compute from " +
                "stored fields.",
        ),
        ErrorManifest(
            FrameworkCodes.QUERY_TIMEOUT,
            504,
            "The query ran longer than its budget allows; narrow it rather than run it again.",
        ),
        ErrorManifest(
            FrameworkCodes.QUERY_MIN_VERSION_NOT_REACHED,
            409,
            "The state read asked for a version the aggregate has not reached within the wait; the problem carries " +
                "its current version: retry later.",
            retry = RetryAdvice.NEW_REQUEST,
            retryAfter = RETRY_AFTER_SECONDS,
        ),
        ErrorManifest(
            FrameworkCodes.QUERY_BUSY,
            429,
            "The query was not run: its store has as many queries running as it allows; retry later.",
            retry = RetryAdvice.NEW_REQUEST,
            retryAfter = RETRY_AFTER_SECONDS,
        ),
        ErrorManifest(
            FrameworkCodes.QUERY_DATASET_UNAVAILABLE,
            409,
            "The dataset or model is served but cannot be queried now, for the reason the problem names: it needs " +
                "revision, its snapshots, events index or sink tables were removed from their store, or the store's " +
                "query-data-source does not see its table.",
        ),
        ErrorManifest(
            FrameworkCodes.QUERY_INDEXES_UNSETTLED,
            409,
            "The calling node's planned query indexes do not all stand yet: the problem names what is missing, " +
                "invalid or building; drop the unplanned ones once they stand.",
            retry = RetryAdvice.NEW_REQUEST,
            retryAfter = RETRY_AFTER_SECONDS,
        ),
        ErrorManifest(
            FrameworkCodes.CALL_COMMAND_FORBIDDEN,
            403,
            "The calling service may not call this command: its wow.callers.<service>.commands do not list it.",
        ),
        ErrorManifest(
            FrameworkCodes.PEER_UNAVAILABLE,
            503,
            "A client reached no node of the peer, or lost the connection before a query's answer; nothing was " +
                "changed, so the request may be sent again.",
            retry = RetryAdvice.NEW_REQUEST,
            retryAfter = RETRY_AFTER_SECONDS,
        ),
    )

    /**
     * The short title of each framework code, a problem's `title` (RFC 9457): a summary that is the same for every
     * occurrence of the code. A code's description in [ALL] explains it further, in the Manifest and the reference.
     */
    val TITLES: Map<String, String> = mapOf(
        FrameworkCodes.AUTH_UNAUTHENTICATED to "Unauthenticated",
        FrameworkCodes.AUTH_FORBIDDEN to "Forbidden",
        FrameworkCodes.AUTH_UNAVAILABLE to "Authorization unavailable",
        FrameworkCodes.AGGREGATE_FORBIDDEN to "Aggregate change forbidden",
        FrameworkCodes.REQUEST_MALFORMED to "Malformed request",
        FrameworkCodes.REQUEST_INVALID to "Invalid request",
        FrameworkCodes.REQUEST_RATE_LIMITED to "Rate limited",
        FrameworkCodes.COMMAND_MALFORMED to "Malformed command",
        FrameworkCodes.COMMAND_INVALID to "Invalid command",
        FrameworkCodes.WAIT_INVALID to "Invalid wait",
        FrameworkCodes.COMMAND_UNHANDLED to "Command not handled",
        FrameworkCodes.AGGREGATE_NOT_FOUND to "Aggregate not found",
        FrameworkCodes.AGGREGATE_EXISTS to "Aggregate exists",
        FrameworkCodes.AGGREGATE_VERSION_MISMATCH to "Version mismatch",
        FrameworkCodes.COMMAND_REQUEST_ID_REUSED to "Request id reused",
        FrameworkCodes.COMMAND_REQUEST_VOIDED to "Request voided",
        FrameworkCodes.COMMAND_CONTENDED to "Command contended",
        FrameworkCodes.AGGREGATE_DELETED to "Aggregate deleted",
        FrameworkCodes.AGGREGATE_HISTORY_INCOMPLETE to "History incomplete",
        FrameworkCodes.COMMAND_BUSY to "Command busy",
        FrameworkCodes.COMMAND_UNKNOWN to "Command outcome unknown",
        FrameworkCodes.COMMAND_FAILED to "Command failed",
        FrameworkCodes.COMMAND_DECIDE_TIMEOUT to "Decision timed out",
        FrameworkCodes.COMMAND_REFUSED to "Command refused",
        FrameworkCodes.COMMAND_UNDECLARED_EVENT to "Undeclared event",
        FrameworkCodes.NODE_CLOSING to "Node closing",
        FrameworkCodes.NODE_STANDBY to "Node on standby",
        FrameworkCodes.NODE_STARTING to "Node starting",
        FrameworkCodes.STORAGE_UNAVAILABLE to "Storage unavailable",
        FrameworkCodes.SCHEDULE_NOT_DUE to "Schedule not due",
        FrameworkCodes.SCHEDULE_JOB_INVALID to "Invalid schedule job",
        FrameworkCodes.LEDGER_STALE to "Stale ledger action",
        FrameworkCodes.SUBSCRIPTION_PARKED to "Subscription parked",
        FrameworkCodes.WAIT_TIMEOUT to "Wait timed out",
        FrameworkCodes.ROUTE_MALFORMED to "Malformed route request",
        FrameworkCodes.ROUTE_NOT_FOUND to "Route not found",
        FrameworkCodes.QUERY_MALFORMED to "Malformed query",
        FrameworkCodes.QUERY_INVALID to "Invalid query",
        FrameworkCodes.QUERY_FAILED to "Query failed",
        FrameworkCodes.QUERY_NOT_FOUND to "No matching record",
        FrameworkCodes.QUERY_DATASET_NOT_FOUND to "Dataset not found",
        FrameworkCodes.QUERY_TOO_MANY_GROUPS to "Too many groups",
        FrameworkCodes.QUERY_OUT_OF_RANGE to "Value out of range",
        FrameworkCodes.QUERY_TIMEOUT to "Query timed out",
        FrameworkCodes.QUERY_MIN_VERSION_NOT_REACHED to "Version not reached",
        FrameworkCodes.QUERY_BUSY to "Query busy",
        FrameworkCodes.QUERY_DATASET_UNAVAILABLE to "Dataset unavailable",
        FrameworkCodes.QUERY_INDEXES_UNSETTLED to "Query indexes unsettled",
        FrameworkCodes.CALL_COMMAND_FORBIDDEN to "Call forbidden",
        FrameworkCodes.PEER_UNAVAILABLE to "Peer unavailable",
    )

    /** [ALL] by code. */
    val BY_CODE: Map<String, ErrorManifest> = ALL.associateBy { it.code }

    /**
     * The exception of a request a boundary did not carry out for [code], said as [message]: its status, retry and
     * `Retry-After` as [ALL] declares them; an unknown framework code (`wow.*`) is a 500 and an application code
     * outside [ALL] is 422 ([DOMAIN_REJECTION_STATUS]), neither retried. Each boundary (the in-process clients and
     * queries, a client's transport) maps its own failures with it, once.
     */
    @JvmStatic
    @JvmOverloads
    fun problemOf(
        code: String,
        message: String,
        result: CommandResult? = null,
        cause: Throwable? = null,
    ): WowProblemException {
        val error = BY_CODE[code]
        val status = error?.status
            ?: if (code.startsWith(FrameworkCodes.PREFIX)) INTERNAL_ERROR_STATUS else DOMAIN_REJECTION_STATUS
        return WowProblemException(
            code,
            status,
            error?.retry ?: RetryAdvice.NONE,
            error?.retryAfter?.seconds,
            message,
            result,
            cause,
        )
    }

    /** The status of a framework code [ALL] does not list. */
    const val INTERNAL_ERROR_STATUS: Int = 500
}
