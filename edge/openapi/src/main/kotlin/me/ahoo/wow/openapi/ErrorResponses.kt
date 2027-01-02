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

package me.ahoo.wow.openapi

import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.manifest.ErrorManifest
import me.ahoo.wow.manifest.ErrorTable
import me.ahoo.wow.manifest.FrameworkErrors
import me.ahoo.wow.manifest.Manifest

/**
 * The problem+json responses of a route, one per status: each lists the error codes answered
 * with it, in its description and as `x-wow-error-codes`.
 *
 * A code's status is the edge's (`wow-http`'s `ErrorStatuses`): the host's [overrides] first, then the table that
 * lists the code: the context's for its domain rejection codes, the Manifest's framework table, or
 * [FrameworkErrors.ALL] for a Manifest that lists none. Any other domain code is 422
 * ([FrameworkErrors.DOMAIN_REJECTION_STATUS]), which every route that sends a domain command lists.
 *
 * Every route lists what the public port answers any request before its route reads it ([PUBLIC], and 406 for an
 * `Accept` it cannot answer), and a route that reads a body what it answers a body it cannot take (413, 415): the
 * route's own codes come on top, so a route of a new kind lists them too.
 */
internal class ErrorResponses(
    manifest: Manifest,
    overrides: Map<String, Int>,
    /** The codes a filter of the host's answers before any route, on every route alike ([OpenApiOptions.filterCodes]). */
    private val filterCodes: List<String> = emptyList(),
) {
    private val table = ErrorTable(manifest, overrides)

    init {
        val unknown = filterCodes.filter { table.framework(it) == null }
        require(unknown.isEmpty()) {
            "OpenApiOptions.filterCodes names $unknown, which is neither a framework code nor one the Manifest " +
                "declares: a filter answers with a code the document can describe."
        }
    }

    private val registered = LinkedHashMap<String, Map<String, Any?>>()

    /** The responses the routes refer to, as `components.responses`, in the order they were first needed. */
    val components: Map<String, Map<String, Any?>> get() = registered

    /** One error a response lists: its [code], or none for an error that is HTTP's alone, and what it means. */
    private data class Entry(val code: String?, val description: String?)

    /**
     * The responses of a route of the [kind] (`command`, `state`, `query`, ...) that answers the framework [codes] and
     * the public port's ([PUBLIC], with 406); with [domain], also the domain rejections of its [context]; with
     * [ifMatch], `wow.aggregate.version-mismatch` as 412 for a request with `If-Match`; with [body], the statuses of a
     * body it cannot take, which carry no Wow code (413, 415); with [unexpected], the 500 of an unexpected failure.
     * With [like], the kind and codes of routes this one differs from at some statuses alone: a status whose list is the
     * same as theirs is theirs, `<scope>.<like kind>.<status>`, and only the others are this [kind]'s.
     *
     * Each is a reference to a component response, `<scope>.<kind>.<status>`: the scope is the [context] for a route
     * with [domain] rejections, whose table is the context's, and `wow` otherwise.
     */
    fun of(
        kind: String,
        codes: List<String>,
        context: String? = null,
        domain: Boolean = false,
        ifMatch: Boolean = false,
        body: Boolean = false,
        unexpected: Boolean = false,
        like: Pair<String, List<String>>? = null,
        notFound: Boolean = false,
    ): Map<String, Any?> {
        val listed = statuses(kind, codes, context, domain, ifMatch, body, unexpected, notFound)
        val alike = like?.let { (name, theirs) ->
            name to statuses(name, theirs, context, domain, ifMatch, body, unexpected, notFound)
        }
        val scope = if (domain) checkNotNull(context) else WowSchemas.PREFIX.removeSuffix(".")
        return listed.entries.associateTo(LinkedHashMap()) { (status, entries) ->
            val name = alike?.takeIf { (_, theirs) -> theirs[status] == entries }?.first ?: kind
            status.toString() to registerOwn("$scope.$name.$status", response(entries))
        }
    }

    /**
     * [register] of [response] as [name], or, when [name] holds another list, under a name of its own content,
     * `<name>.<digest>`: two routes of one kind list different codes (the state read and the trace), which never meet
     * at one status with the tables' statuses, and do once a host moves one of those codes to a status the other route
     * lists (#9829). The document of the tables' statuses keeps its names.
     * Under such an override the plain name is the list registered first, so which route's list it names follows the
     * routes a document holds and their order; each name still refers to one content, and the others' are digests.
     */
    private fun registerOwn(name: String, response: Map<String, Any?>): Map<String, Any?> {
        val known = registered[name]
        return if (known == null || known == response) {
            register(name, response)
        } else {
            register("$name.${"%08x".format(response.toString().hashCode())}", response)
        }
    }

    /** What [of] lists, by status: the entries of each. */
    private fun statuses(
        kind: String,
        codes: List<String>,
        context: String?,
        domain: Boolean,
        ifMatch: Boolean,
        body: Boolean,
        unexpected: Boolean,
        notFound: Boolean = false,
    ): Map<Int, List<Entry>> {
        val entries = mutableListOf<Pair<Int, Entry>>()
        (codes + PUBLIC + filterCodes).distinct().map(::frameworkError)
            .forEach { entries += table.status(it) to Entry(it.code, wordsFor(kind, it)) }
        if (notFound) {
            entries += NOT_FOUND_STATUS to Entry(null, NOT_FOUND)
        }
        if (ifMatch && table.configured(FrameworkCodes.AGGREGATE_VERSION_MISMATCH) == null) {
            entries += FrameworkErrors.PRECONDITION_FAILED_STATUS to Entry(
                FrameworkCodes.AGGREGATE_VERSION_MISMATCH,
                "The aggregate is not at the version If-Match names.",
            )
        }
        if (domain) {
            table.contextErrors(context).filterNot { it.code.startsWith(FrameworkCodes.PREFIX) }.forEach {
                entries += table.status(it) to Entry(it.code, it.description)
            }
            entries += FrameworkErrors.DOMAIN_REJECTION_STATUS to Entry(null, DOMAIN_REJECTION)
        }
        http(body, typed = false, unexpected).forEach { (status, text) -> entries += status to Entry(null, text) }
        return entries.groupBy({ it.first }, { it.second }).toSortedMap()
    }

    /**
     * The responses of the service route [name] of [context]: the framework's answers to a route ([ROUTE], the public
     * port's among them, with 406, 413 and 415 when it takes a [body], and 415 when it is [typed], a `POST`), in a
     * route's words, and the statuses of the
     * codes it refuses with, its [errors], each with the codes of that status
     * alone. A status the framework's codes alone answer is the shared `wow.route.<status>` (another list there, under
     * a host's override, its own by [registerOwn]); one that carries a code of
     * the route's is the route's own, `<context>.route.<name>.<status>`. A route refuses with its codes' statuses, so
     * it lists no `422` of a domain rejection it does not list. A code's status is the edge's: the host's override,
     * else its table's.
     *
     * @throws IllegalStateException naming the route and the code, for a code neither the context's table nor the
     * framework's declares: the guard of a Manifest that was never merged, since the merger refuses such a route.
     */
    fun ofRoute(context: String, name: String, errors: List<String>, body: Boolean, typed: Boolean): Map<String, Any?> {
        val answers = (ROUTE + PUBLIC + filterCodes).distinct().map(::frameworkError)
            .map { table.status(it) to Entry(it.code, routeWords(it)) } +
            http(body, typed, unexpected = true).map { (status, description) -> status to Entry(null, description) }
        val own = errors.map { code ->
            val error = checkNotNull(table.find(code, context)) {
                "Service route $context.$name refuses with $code, which neither its context nor the framework declares."
            }
            table.status(error) to Entry(error.code, error.description)
        }
        val routeStatuses = own.map { it.first }.toSet()
        return (answers + own).groupBy({ it.first }, { it.second }).toSortedMap()
            .entries.associateTo(LinkedHashMap()) { (status, listed) ->
                // A service route's refusal carries no Wow-Freshness, whichever codes it lists.
                val refusal = response(listed, freshnessOnNotFound = false)
                if (status in routeStatuses) {
                    status.toString() to register("$context.route.$name.$status", refusal)
                } else {
                    // Routes with and without a body list different answers at 413 and 415, which meet a framework
                    // code once a host moves it there (#9829).
                    status.toString() to registerOwn("${WowSchemas.PREFIX}route.$status", refusal)
                }
            }
    }

    /**
     * The statuses without a Wow code a route answers: 406, the server's own 408, 414 and 431, met before any route
     * reads the request (or while its body stalls, `wow.http.read-timeout`), 413 and 415 when it reads a [body], 415
     * when it is [typed], a `POST` taking `application/json` with no body too (#7331), and the 500 of an [unexpected]
     * failure, which says nothing of its cause (#7317).
     */
    private fun http(body: Boolean, typed: Boolean, unexpected: Boolean): List<Pair<Int, String>> =
        listOf(NOT_ACCEPTABLE, REQUEST_TIMEOUT, URI_TOO_LONG, HEADERS_TOO_LARGE) +
            (if (body) listOf(CONTENT_TOO_LARGE) else emptyList()) +
            (if (body || typed) listOf(UNSUPPORTED_MEDIA_TYPE) else emptyList()) +
            (if (unexpected) listOf(UNEXPECTED) else emptyList())

    /** What a framework code means for a service route, which sends no command. */
    private fun routeWords(error: ErrorManifest): String? = ROUTE_WORDS[error.code] ?: error.description

    /** What a framework code means on routes of [kind], when the catalog's default wording is narrower than the route. */
    private fun wordsFor(kind: String, error: ErrorManifest): String? =
        KIND_WORDS[kind]?.get(error.code) ?: error.description

    /** A reference to the component response [name], registering [response] as it. */
    fun register(name: String, response: Map<String, Any?>): Map<String, Any?> {
        val known = registered.putIfAbsent(name, response)
        check(known == null || known == response) { "The response $name is registered with another content." }
        return Json.ref(RESPONSES, name)
    }

    /**
     * The response that lists [entries]. With [freshnessOnNotFound], one that lists `wow.query.not-found` declares the
     * `Wow-Freshness` a query's or a dataset's `404` carries; a service route's refusal carries none.
     */
    private fun response(entries: List<Entry>, freshnessOnNotFound: Boolean = true): Map<String, Any?> {
        val codes = entries.mapNotNull { it.code }.distinct()
        val headers = linkedMapOf<String, Any?>()
        if (codes.any(::retried)) {
            headers[WowHttpContract.RETRY_AFTER_HEADER] =
                Json.ref(Json.HEADERS, WowHttpContract.RETRY_AFTER_HEADER)
        }
        if (freshnessOnNotFound && FrameworkCodes.QUERY_NOT_FOUND in codes) {
            headers[WowHttpContract.FRESHNESS_HEADER] =
                if (FrameworkCodes.QUERY_DATASET_NOT_FOUND in codes) {
                    Json.obj(
                        "description" to "Present on `wow.query.not-found` (`single` with no match); absent on " +
                            "`wow.query.dataset-not-found`.",
                        "schema" to Json.obj("type" to "string", "enum" to WowHttpContract.FRESHNESS_VALUES),
                    )
                } else {
                    Json.ref(Json.HEADERS, WowHttpContract.FRESHNESS_HEADER)
                }
        }
        return Json.obj(
            "description" to entries.distinct().joinToString("\n") { entry ->
                listOfNotNull(entry.code?.let { "`$it`" }, entry.description).joinToString(": ")
            },
            "headers" to headers.takeIf { it.isNotEmpty() },
            "content" to Json.obj(PROBLEM_JSON to Json.obj("schema" to Json.schemaRef(WowSchemas.PROBLEM))),
            Json.ERROR_CODES to codes.takeIf { it.isNotEmpty() },
        )
    }

    private fun frameworkError(code: String): ErrorManifest =
        checkNotNull(table.framework(code)) { "Unknown framework error code: $code" }

    /**
     * Whether a problem of [code] carries `Retry-After`: as the edge's problem decides it, when the error catalog's
     * retry of the code is not none ([FrameworkErrors.BY_CODE]); a code the catalog does not list, a domain's, carries
     * none.
     */
    private fun retried(
        code: String
    ): Boolean = (FrameworkErrors.BY_CODE[code]?.retry ?: RetryAdvice.NONE) != RetryAdvice.NONE

    companion object {
        const val PROBLEM_JSON: String = "application/problem+json"
        const val RESPONSES: String = "responses"
        private const val DOMAIN_REJECTION =
            "A rejection by the domain, with the code it chose; the problem carries the command's result."

        /** The framework codes no documented route answers, initialized before [COMMAND] reads them. */
        private val NOT_ROUTED = setOf(
            FrameworkCodes.CALL_COMMAND_FORBIDDEN,
            FrameworkCodes.LEDGER_STALE,
            FrameworkCodes.REQUEST_INVALID,
            FrameworkCodes.ROUTE_NOT_FOUND,
            FrameworkCodes.SCHEDULE_NOT_DUE,
        )

        /**
         * The framework codes a command route does not answer though another route does (#7317): a service route's
         * parameter that does not read ([ROUTE]), a job command's job that is not one ([JOB_COMMAND]), and the codes a
         * filter answers before any route, on every route alike once the host has the filter
         * ([OpenApiOptions.filterCodes]: CoSec's rate limit and its unavailable store).
         */
        private val NOT_A_COMMAND_ROUTE = setOf(
            FrameworkCodes.ROUTE_MALFORMED,
            FrameworkCodes.SCHEDULE_JOB_INVALID,
            FrameworkCodes.REQUEST_RATE_LIMITED,
            FrameworkCodes.AUTH_UNAVAILABLE,
        )

        /**
         * The codes a command route answers: every framework code but the query ones, the internal port's call code
         * ([FrameworkCodes.CALL_COMMAND_FORBIDDEN]), the ledger's stale action ([FrameworkCodes.LEDGER_STALE],
         * answered to a ledger command, which arrives on the command topic), an application route's failed
         * validation ([FrameworkCodes.REQUEST_INVALID]) and a timer's command delivered early
         * ([FrameworkCodes.SCHEDULE_NOT_DUE], inside the node), which no documented route answers; and but the codes
         * of another route or of a filter ([NOT_A_COMMAND_ROUTE]).
         */
        val COMMAND: List<String> = FrameworkErrors.ALL.map { it.code }
            .filterNot { it.startsWith(QUERY_PREFIX) || it in NOT_ROUTED || it in NOT_A_COMMAND_ROUTE }

        /** The codes a job command route answers: a command route's, and a job that its body does not make one. */
        val JOB_COMMAND: List<String> = COMMAND + FrameworkCodes.SCHEDULE_JOB_INVALID

        /**
         * Undecided or backend failures any read route (state, trace, query, descriptor, or dataset catalog) can
         * answer with independently of host [OpenApiOptions.filterCodes]: execution failure (500), bulkhead full
         * (429), timeout (504), unavailable storage (503), rate-limited (429), authorizer unavailable (503), or
         * upstream peer unavailable (503).
         */
        private val READ_UNDECIDED: List<String> = listOf(
            FrameworkCodes.QUERY_FAILED,
            FrameworkCodes.QUERY_BUSY,
            FrameworkCodes.QUERY_TIMEOUT,
            FrameworkCodes.STORAGE_UNAVAILABLE,
            FrameworkCodes.REQUEST_RATE_LIMITED,
            FrameworkCodes.AUTH_UNAVAILABLE,
            FrameworkCodes.PEER_UNAVAILABLE,
        )

        /**
         * The codes a state read or a trace answers: a parameter it cannot read, or a replay longer than
         * the node's bound, is a query error; whatever the caller may not see is not found; a replay
         * runs under the log store's query bulkhead; a log that lost a version or holds one twice is
         * `wow.aggregate.history-incomplete`; and [READ_UNDECIDED] covers authorizer/policy timeouts, failures,
         * bulkheads, and undecided outages.
         */
        val STATE: List<String> = listOf(
            FrameworkCodes.AUTH_UNAUTHENTICATED,
            FrameworkCodes.AUTH_FORBIDDEN,
            FrameworkCodes.QUERY_MALFORMED,
            FrameworkCodes.QUERY_INVALID,
            FrameworkCodes.AGGREGATE_NOT_FOUND,
            FrameworkCodes.AGGREGATE_HISTORY_INCOMPLETE,
        ) + READ_UNDECIDED

        /** The query codes only an operator's route answers, which no public document lists: the drop's. */
        private val OPS_ONLY = setOf(FrameworkCodes.QUERY_INDEXES_UNSETTLED)

        /**
         * The codes a state read answers: a [STATE] code, or a minimum version not reached within its wait.
         */
        val STATE_READ: List<String> = STATE + FrameworkCodes.QUERY_MIN_VERSION_NOT_REACHED

        /**
         * The codes a query answers: the query codes but a dataset's own and a state read's,
         * `wow.query.not-found` a `single` one that matches nothing among them, `wow.query.dataset-unavailable`
         * a model's too (its snapshot table or events index removed, #7317, #10433, or its snapshot or log table one
         * the store's `query-data-source` does not see, #10345), and [READ_UNDECIDED].
         */
        val QUERY: List<String> = (
            listOf(FrameworkCodes.AUTH_UNAUTHENTICATED, FrameworkCodes.AUTH_FORBIDDEN) +
                FrameworkErrors.ALL.map { it.code }.filter {
                    it.startsWith(QUERY_PREFIX) && it != FrameworkCodes.QUERY_DATASET_NOT_FOUND && it !in OPS_ONLY &&
                        it != FrameworkCodes.QUERY_MIN_VERSION_NOT_REACHED
                } +
                FrameworkCodes.STORAGE_UNAVAILABLE +
                // A streamed `list` while the node stops (QueryHandler's stream, #7317): one operation takes every kind.
                FrameworkCodes.NODE_CLOSING +
                READ_UNDECIDED
            ).distinct()

        /**
         * The codes a dataset query answers: a query's ([QUERY], including `wow.query.busy`,
         * `wow.query.dataset-unavailable`, and [READ_UNDECIDED], which also covers governed source authorizers
         * and owning services) plus `wow.query.dataset-not-found`, one not served to the caller.
         */
        val DATASET_QUERY: List<String> = QUERY + FrameworkCodes.QUERY_DATASET_NOT_FOUND

        /**
         * The codes a query model's capability descriptor answers: `wow.auth.forbidden` and `wow.query.malformed`
         * when read authorizers refuse the caller, `wow.query.invalid` for a query parameter it reads none of (#7528),
         * and [READ_UNDECIDED] for authorizer/policy failures, timeouts, bulkheads, and outages.
         */
        val DESCRIPTOR: List<String> = listOf(
            FrameworkCodes.AUTH_UNAUTHENTICATED,
            FrameworkCodes.AUTH_FORBIDDEN,
            FrameworkCodes.QUERY_MALFORMED,
            FrameworkCodes.QUERY_INVALID,
        ) + READ_UNDECIDED

        /**
         * The codes a dataset's descriptor answers: a model's ([DESCRIPTOR]) plus the dataset's own
         * (`wow.query.dataset-unavailable`, `wow.query.dataset-not-found`). A `Wow-Scope` that does not parse is the
         * public port's `wow.request.malformed`, as on every route ([PUBLIC]). Unlike a dataset query, a descriptor
         * does not evaluate governed-source access policies, so its wording attributes undecided codes to dataset-level
         * authorization/policy checks alone.
         */
        val DATASET_DESCRIPTOR: List<String> = DESCRIPTOR +
            FrameworkCodes.QUERY_DATASET_UNAVAILABLE +
            FrameworkCodes.QUERY_DATASET_NOT_FOUND

        /**
         * The codes the dataset list answers: a `Wow-Scope` that does not parse among the public port's ([PUBLIC]),
         * `wow.query.invalid` for an unsupported or malformed query parameter (#7528), and [READ_UNDECIDED] (undecided
         * authorization/policy outages, timeouts, bulkheads, storage outages, and unexpected failures), which fail
         * visibly rather than omitting datasets (#11752). Decided `ReadAuthorizer` refusals (including
         * `wow.query.malformed` and application codes) omit the dataset from the 200 list rather than answering an
         * error.
         */
        val DATASET_LIST: List<String> = listOf(
            FrameworkCodes.AUTH_UNAUTHENTICATED,
            FrameworkCodes.AUTH_FORBIDDEN,
            FrameworkCodes.QUERY_INVALID,
        ) + READ_UNDECIDED

        /**
         * What the public port answers any request with before its route reads it: an unknown `Wow-` header, one given
         * twice, matrix parameters in the path, or a `Wow-Scope` that does not parse (400 `wow.request.malformed`, on
         * every route, and a query parameter on a document's); `Wow-Call` or `Wow-Reveal`, a space
         * the caller does not act in (`Wow-Space`), or a service identity (403 `wow.auth.forbidden`); and no
         * credentials (401 `wow.auth.unauthenticated`). Every route lists them.
         */
        val PUBLIC: List<String> = listOf(
            FrameworkCodes.AUTH_UNAUTHENTICATED,
            FrameworkCodes.AUTH_FORBIDDEN,
            FrameworkCodes.REQUEST_MALFORMED,
        )

        /** The codes of the framework's own endpoints: the public port's alone ([PUBLIC]). */
        val FRAMEWORK: List<String> = PUBLIC

        /** Operational routes that read a JSON body (schedule triggers, parked list/entry). */
        val OPS_BODY: List<String> = listOf(
            FrameworkCodes.AUTH_UNAUTHENTICATED,
            FrameworkCodes.AUTH_FORBIDDEN,
            FrameworkCodes.COMMAND_MALFORMED,
            FrameworkCodes.STORAGE_UNAVAILABLE,
        )

        /** Operational routes that mutate a parked entry (retry, skip, mark-recoverable, apply-retry-spec). */
        val OPS_PARKED_ACTION: List<String> = OPS_BODY + FrameworkCodes.LEDGER_STALE

        /** Operational read of the node's subscriptions. */
        val OPS_SUBSCRIPTIONS: List<String> = listOf(
            FrameworkCodes.AUTH_UNAUTHENTICATED,
            FrameworkCodes.AUTH_FORBIDDEN,
            FrameworkCodes.STORAGE_UNAVAILABLE,
        )

        /** Operational drop of unplanned query indexes. */
        val OPS_QUERY_INDEXES: List<String> = OPS_BODY + FrameworkCodes.QUERY_INDEXES_UNSETTLED

        private const val NOT_FOUND_STATUS = 404
        private const val NOT_FOUND = "Not Found: the operational target does not exist or is not visible to the caller."

        /** A service route's: its caller refused, a parameter that does not read, and a failure. */
        val ROUTE: List<String> = listOf(
            FrameworkCodes.AUTH_UNAUTHENTICATED,
            FrameworkCodes.AUTH_FORBIDDEN,
            FrameworkCodes.ROUTE_MALFORMED,
        )

        /** The framework codes whose description speaks of a command, as a route's answers say them. */
        private val ROUTE_WORDS: Map<String, String> = mapOf(
            FrameworkCodes.AUTH_FORBIDDEN to "The caller may not call this route: an authorizer refused it, or it " +
                "names a scope it may not act in.",
        )

        /** Model-neutral wording for undecided read-authorizer codes shared by state, query, and descriptor routes. */
        private val READ_AUTHORIZER_WORDS: Map<String, String> = mapOf(
            FrameworkCodes.AUTH_UNAVAILABLE to "A read authorizer could not decide whether the request may proceed; " +
                "nothing was done, so it may be sent again.",
            FrameworkCodes.PEER_UNAVAILABLE to "An upstream service could not be reached while authorizing the read; " +
                "nothing was done, so the request may be sent again.",
            FrameworkCodes.REQUEST_RATE_LIMITED to "A read authorizer or rate limiter refused the request for a rate " +
                "limit; nothing was done, so it may be sent again after Retry-After.",
        )

        /** Read-route `wow.auth.forbidden` wording noting that custom read authorizers may answer with other codes. */
        private val READ_FORBIDDEN_WORDS: Map<String, String> = mapOf(
            FrameworkCodes.AUTH_FORBIDDEN to "The caller may not perform this read or act across the requested " +
                "scope. A read authorizer may refuse with another code instead, an application's own among them, at " +
                "that code's status (422 for an application code no table lists).",
        )

        /** Wording for `wow.query.timeout` and `wow.query.failed` on non-query reads (state, descriptors, catalog). */
        private val NON_QUERY_READ_FAILURES: Map<String, String> = mapOf(
            FrameworkCodes.QUERY_TIMEOUT to "Authorizing or preparing the read timed out before it completed.",
            FrameworkCodes.QUERY_FAILED to "Authorizing or preparing the read failed on the server.",
        )

        /** Descriptor-specific `wow.query.malformed` wording: a `GET` descriptor takes no query body. */
        private val DESCRIPTOR_MALFORMED_WORDS: Map<String, String> = mapOf(
            FrameworkCodes.QUERY_MALFORMED to "The caller or request was refused as malformed while describing the " +
                "model (for example, a read authorizer refused a caller missing required context).",
        )

        /** Route-kind overrides where a framework code's default wording names CoSec alone or needs narrow scope. */
        private val KIND_WORDS: Map<String, Map<String, String>> = mapOf(
            "state" to (READ_FORBIDDEN_WORDS + READ_AUTHORIZER_WORDS + NON_QUERY_READ_FAILURES),
            "query" to (READ_FORBIDDEN_WORDS + READ_AUTHORIZER_WORDS),
            "descriptor" to (
                READ_FORBIDDEN_WORDS + READ_AUTHORIZER_WORDS + NON_QUERY_READ_FAILURES + DESCRIPTOR_MALFORMED_WORDS
                ),
            "dataset-query" to (
                READ_FORBIDDEN_WORDS + mapOf(
                    FrameworkCodes.AUTH_UNAVAILABLE to "An authorizer or dataset policy could not decide whether the " +
                        "request or a governed dataset source may proceed; nothing was done, so it may be sent again.",
                    FrameworkCodes.PEER_UNAVAILABLE to "A governed dataset source's owning service or policy peer could " +
                        "not be reached or did not answer in time; nothing was done, so the request may be sent again.",
                    FrameworkCodes.REQUEST_RATE_LIMITED to "An authorizer, dataset policy, governed source, or rate " +
                        "limiter refused the request for a rate limit; nothing was done, so it may be sent again after " +
                        "Retry-After.",
                )
                ),
            "dataset-descriptor" to (
                READ_FORBIDDEN_WORDS + NON_QUERY_READ_FAILURES + DESCRIPTOR_MALFORMED_WORDS + mapOf(
                    FrameworkCodes.AUTH_UNAVAILABLE to "An authorizer or dataset policy could not decide whether the " +
                        "caller may describe this dataset; nothing was done, so the request may be sent again.",
                    FrameworkCodes.PEER_UNAVAILABLE to "An upstream service could not be reached while authorizing this " +
                        "dataset descriptor; nothing was done, so the request may be sent again.",
                    FrameworkCodes.REQUEST_RATE_LIMITED to "An authorizer, dataset policy, or rate limiter refused this " +
                        "dataset descriptor request for a rate limit; nothing was done, so it may be sent again after " +
                        "Retry-After.",
                )
                ),
            "datasets" to (
                NON_QUERY_READ_FAILURES + mapOf(
                    FrameworkCodes.AUTH_UNAVAILABLE to "An authorizer or dataset policy could not decide whether the " +
                        "caller sees a dataset; nothing was done, so the request may be sent again.",
                    FrameworkCodes.PEER_UNAVAILABLE to "An upstream service could not be reached while deciding dataset " +
                        "catalog visibility; nothing was done, so the request may be sent again.",
                    FrameworkCodes.REQUEST_RATE_LIMITED to "An authorizer, dataset policy, or rate limiter refused the " +
                        "request for a rate limit; nothing was done, so it may be sent again after Retry-After.",
                )
                ),
        )

        private const val QUERY_PREFIX = "wow.query."

        /** A route that answers no type the request accepts. */
        val NOT_ACCEPTABLE: Pair<Int, String> = 406 to "Not Acceptable: the route answers in none of the types Accept names."

        /** A request body that stalled longer than the server's read timeout (`wow.http.read-timeout`) (#7997). */
        val REQUEST_TIMEOUT: Pair<Int, String> = 408 to REQUEST_TIMEOUT_TEXT

        private const val REQUEST_TIMEOUT_TEXT =
            "Request Timeout: nothing of the request's body was read within the server's read timeout " +
                "(`wow.http.read-timeout`)."

        /** A request line longer than the server takes (`server.netty.max-initial-line-length`), before any route. */
        val URI_TOO_LONG: Pair<Int, String> = 414 to "URI Too Long: the request line is longer than this server takes."

        /** A header block larger than the server takes (`server.max-http-request-header-size`), before any route. */
        val HEADERS_TOO_LARGE: Pair<Int, String> = 431 to HEADERS_TOO_LARGE_TEXT

        private const val HEADERS_TOO_LARGE_TEXT =
            "Request Header Fields Too Large: the request's headers are larger than this server takes."

        /** An unexpected failure: a 500 that says nothing of its cause, which the route logs (#7317). */
        val UNEXPECTED: Pair<Int, String> =
            500 to "Internal Server Error: an unexpected failure, which the answer says nothing of; it is logged."

        /** A body larger than the server takes in memory (`spring.http.codecs.max-in-memory-size`). */
        val CONTENT_TOO_LARGE: Pair<Int, String> = 413 to "Content Too Large: the body is larger than this server takes."

        /** A body sent as another type than JSON, or with no Content-Type, and a `POST` with no type (#7331). */
        val UNSUPPORTED_MEDIA_TYPE: Pair<Int, String> = 415 to "Unsupported Media Type: the body is sent with " +
            "Content-Type application/json, and so is a POST to a command or a service route with no body."
    }
}
