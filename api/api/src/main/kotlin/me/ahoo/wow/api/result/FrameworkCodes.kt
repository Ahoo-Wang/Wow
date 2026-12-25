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

package me.ahoo.wow.api.result

/**
 * The error codes the framework itself answers with, `wow.*`, once, where every
 * module that produces or reads one sees them: the kernel's rejections, admission's, the runtime's results, the query
 * routes' and the internal port's. A domain's own codes are not among them, and a domain does not reject with one.
 *
 * The Manifest's error table (`FrameworkErrors` in `wow-manifest`, the JSON contract with each code's HTTP status and
 * description) holds the same codes; a test of `wow-manifest` checks that the two name the same set.
 */
object FrameworkCodes {
    const val AUTH_UNAUTHENTICATED: String = "wow.auth.unauthenticated"
    const val AUTH_FORBIDDEN: String = "wow.auth.forbidden"

    /**
     * CoSec could not decide whether the request may proceed (its `unavailable`), as Wow writes CoSec's refusals when
     * `wow.cosec.problems` is `wow`. Wow itself answers no request with it. Its headers are CoSec's, which sets no
     * `Retry-After` on a 503: the catalog's wait for it is the default a client waits, never a header's value.
     */
    const val AUTH_UNAVAILABLE: String = "wow.auth.unavailable"
    const val AGGREGATE_FORBIDDEN: String = "wow.aggregate.forbidden"
    const val REQUEST_MALFORMED: String = "wow.request.malformed"
    const val REQUEST_INVALID: String = "wow.request.invalid"

    /**
     * CoSec refused the request for a rate limit it spent (its `too-many-requests`), as Wow writes CoSec's refusals
     * when `wow.cosec.problems` is `wow`. Wow itself answers no request with it.
     */
    const val REQUEST_RATE_LIMITED: String = "wow.request.rate-limited"
    const val COMMAND_MALFORMED: String = "wow.command.malformed"
    const val COMMAND_INVALID: String = "wow.command.invalid"
    const val WAIT_INVALID: String = "wow.wait.invalid"
    const val COMMAND_UNHANDLED: String = "wow.command.unhandled"
    const val AGGREGATE_NOT_FOUND: String = "wow.aggregate.not-found"
    const val AGGREGATE_EXISTS: String = "wow.aggregate.exists"
    const val AGGREGATE_VERSION_MISMATCH: String = "wow.aggregate.version-mismatch"
    const val COMMAND_REQUEST_ID_REUSED: String = "wow.command.request-id-reused"

    /**
     * The command's request was voided: its key reservation expired before it committed, and the key was taken over.
     * No attempt of the request ever commits, so every retry is answered the same: the command is sent again under a
     * new request id.
     */
    const val COMMAND_REQUEST_VOIDED: String = "wow.command.request-voided"
    const val COMMAND_CONTENDED: String = "wow.command.contended"
    const val AGGREGATE_DELETED: String = "wow.aggregate.deleted"

    /**
     * The aggregate's log lost a version or holds one twice, and the command or state read needs it; the problem names
     * the aggregate and the version. A command committed nothing, and a retry fails alike until the log is restored.
     */
    const val AGGREGATE_HISTORY_INCOMPLETE: String = "wow.aggregate.history-incomplete"
    const val COMMAND_BUSY: String = "wow.command.busy"
    const val COMMAND_UNKNOWN: String = "wow.command.unknown"
    const val COMMAND_FAILED: String = "wow.command.failed"
    const val COMMAND_DECIDE_TIMEOUT: String = "wow.command.decide-timeout"
    const val COMMAND_REFUSED: String = "wow.command.refused"
    const val COMMAND_UNDECLARED_EVENT: String = "wow.command.undeclared-event"
    const val NODE_CLOSING: String = "wow.node.closing"
    const val NODE_STANDBY: String = "wow.node.standby"

    /**
     * The node is starting: its ports may be up before it is ready to join the cluster, and until then it has not
     * decided whether it is on standby nor readied its stores and topics, so it refuses commands; another node of the
     * service may take one.
     */
    const val NODE_STARTING: String = "wow.node.starting"
    const val STORAGE_UNAVAILABLE: String = "wow.storage.unavailable"
    const val SCHEDULE_NOT_DUE: String = "wow.schedule.not-due"
    const val SCHEDULE_JOB_INVALID: String = "wow.schedule.job-invalid"
    const val SUBSCRIPTION_PARKED: String = "wow.subscription.parked"
    const val LEDGER_STALE: String = "wow.ledger.stale"
    const val WAIT_TIMEOUT: String = "wow.wait.timeout"
    const val ROUTE_MALFORMED: String = "wow.route.malformed"

    /**
     * This node serves no route at the reserved path on its internal port (a query model, state read or system command
     * this node does not have yet, e.g. during a rolling update): retry against another node.
     */
    const val ROUTE_NOT_FOUND: String = "wow.route.not-found"
    const val QUERY_MALFORMED: String = "wow.query.malformed"
    const val QUERY_INVALID: String = "wow.query.invalid"
    const val QUERY_FAILED: String = "wow.query.failed"
    const val QUERY_TIMEOUT: String = "wow.query.timeout"
    const val QUERY_BUSY: String = "wow.query.busy"
    const val QUERY_MIN_VERSION_NOT_REACHED: String = "wow.query.min-version-not-reached"

    /**
     * A served dataset cannot be queried now; nor can a snapshot model whose snapshots were removed from their store,
     * an `events` model whose events index was removed, a dataset whose sink tables were removed or are unreadable, or
     * a snapshot or `events` model whose table the store's `query-data-source` does not see.
     */
    const val QUERY_DATASET_UNAVAILABLE: String = "wow.query.dataset-unavailable"
    const val QUERY_NOT_FOUND: String = "wow.query.not-found"

    /** No dataset of the requested name is served to the caller. */
    const val QUERY_DATASET_NOT_FOUND: String = "wow.query.dataset-not-found"

    /** An aggregation that does not name both a sort and a limit exceeded its group limit. */
    const val QUERY_TOO_MANY_GROUPS: String = "wow.query.too-many-groups"

    /** A computed value of the query went beyond a double's range on its backend, which refused the query. */
    const val QUERY_OUT_OF_RANGE: String = "wow.query.out-of-range"

    /**
     * The operator's drop of an aggregate type's unplanned query indexes found the calling node's plan not wholly
     * standing: a planned index is missing, invalid or building. A later identical call may pass once it stands.
     */
    const val QUERY_INDEXES_UNSETTLED: String = "wow.query.indexes-unsettled"
    const val CALL_COMMAND_FORBIDDEN: String = "wow.call.command-forbidden"

    /** A client reached no node of the peer, or lost a query's connection before its answer; it may be sent again. */
    const val PEER_UNAVAILABLE: String = "wow.peer.unavailable"

    /** The prefix every framework code starts with, which a domain's own codes do not. */
    const val PREFIX: String = "wow."

    /** Every framework code. */
    @JvmField
    val ALL: Set<String> = setOf(
        AUTH_UNAUTHENTICATED,
        AUTH_FORBIDDEN,
        AUTH_UNAVAILABLE,
        AGGREGATE_FORBIDDEN,
        REQUEST_MALFORMED,
        REQUEST_INVALID,
        REQUEST_RATE_LIMITED,
        COMMAND_MALFORMED,
        COMMAND_INVALID,
        WAIT_INVALID,
        COMMAND_UNHANDLED,
        AGGREGATE_NOT_FOUND,
        AGGREGATE_EXISTS,
        AGGREGATE_VERSION_MISMATCH,
        COMMAND_REQUEST_ID_REUSED,
        COMMAND_REQUEST_VOIDED,
        COMMAND_CONTENDED,
        AGGREGATE_DELETED,
        AGGREGATE_HISTORY_INCOMPLETE,
        COMMAND_BUSY,
        COMMAND_UNKNOWN,
        COMMAND_FAILED,
        COMMAND_DECIDE_TIMEOUT,
        COMMAND_REFUSED,
        COMMAND_UNDECLARED_EVENT,
        NODE_CLOSING,
        NODE_STANDBY,
        NODE_STARTING,
        STORAGE_UNAVAILABLE,
        SCHEDULE_NOT_DUE,
        SCHEDULE_JOB_INVALID,
        SUBSCRIPTION_PARKED,
        LEDGER_STALE,
        WAIT_TIMEOUT,
        ROUTE_MALFORMED,
        ROUTE_NOT_FOUND,
        QUERY_MALFORMED,
        QUERY_INVALID,
        QUERY_FAILED,
        QUERY_TIMEOUT,
        QUERY_BUSY,
        QUERY_MIN_VERSION_NOT_REACHED,
        QUERY_DATASET_UNAVAILABLE,
        QUERY_NOT_FOUND,
        QUERY_DATASET_NOT_FOUND,
        QUERY_TOO_MANY_GROUPS,
        QUERY_OUT_OF_RANGE,
        QUERY_INDEXES_UNSETTLED,
        CALL_COMMAND_FORBIDDEN,
        PEER_UNAVAILABLE,
    )
}
