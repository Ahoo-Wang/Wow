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

package me.ahoo.wow.test.server

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.wire.ScopeHeader
import me.ahoo.wow.api.wire.WaitHeader
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.CallPermits
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.http.internal.InternalPort
import me.ahoo.wow.http.internal.InternalPortSettings
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.Problem
import me.ahoo.wow.manifest.ClassPathContracts
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.FrameworkErrors
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.schemaClassName
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.spi.SystemCommandGroups
import me.ahoo.wow.spi.id.GlobalIdGenerator
import me.ahoo.wow.spi.json.BodyAggregateIds
import me.ahoo.wow.spi.json.WowJson
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.InvalidMediaTypeException
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.awaitBodyOrNull
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.coRouter
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectReader
import tools.jackson.databind.node.ObjectNode
import java.net.URI
import java.util.Locale
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * Starts a fake of the peer service that serves [context], on a port of the loopback interface the system chooses:
 * the call routes of its internal port, which a saga's synchronous call and a service's `wow-client` send its commands
 * to. Its commands and their routes are the ones its api module's contract on the class path declares, as the caller
 * finds them. Give it to the server under test ([wowServer]'s `peers`), which then calls it at its [FakePeer.url].
 *
 * [callers] are the commands each calling service may send it, by service name, as the peer's own
 * `wow.callers.<service>.commands` gives them ([CallPermits]): none by default, a peer whose configuration lists no
 * callers, which allows every domain command and refuses every system command (`wow.*`). A saga that calls a peer's
 * system command states the peer's permit, as the peer's configuration must:
 * `fakePeer("eshop-ordering", callers = mapOf("eshop-basket" to listOf("wow.lifecycle.DeleteAggregate")))`.
 *
 * ```kotlin
 * fakePeer("eshop-ordering").use { ordering ->
 *     wowServer<BasketServer>("dev", peers = listOf(ordering)).use { basket ->
 *         // check out the basket: its saga calls the ordering
 *         ordering.called<SubmitOrder>().operator!!.id.assert().isEqualTo("alice")
 *     }
 * }
 * ```
 */
fun fakePeer(context: String, callers: Map<String, List<String>> = emptyMap()): FakePeer =
    FakePeer(context, Thread.currentThread().contextClassLoader, callers)

/**
 * A fake of the peer service of [context] ([fakePeer]): it records each call it takes ([calls]), decoded as the peer's
 * node would decode it, and answers it as [answer] says, a success by default. It refuses a request that names no
 * service (`Wow-Service`) or no root command (`Wow-Call`) with 403 `wow.auth.forbidden`, and a command the calling
 * service may not call with 403 `wow.call.command-forbidden` ([CallPermits]): as a peer whose configuration lists no
 * `wow.callers`, every system command (`wow.*`, the lifecycle's restore among them). It mirrors the internal port's
 * malformed-request refusals without recording the call: a query parameter, a malformed `Wow-Scope` or `If-Match` is
 * 400 `wow.request.malformed` (`If-Match: *` on a creation command is 412 `wow.aggregate.version-mismatch`), a
 * malformed `Wow-Wait` or `Wow-Wait-Timeout` is 400 `wow.wait.invalid`, a non-JSON or missing `Content-Type` on a
 * body or `POST` is 415, and a blank or unparseable `Wow-Call`, a blank `Wow-Request-Id`, a `Wow-Scope` on a call, or
 * a body that is not JSON or does not read as its command's class is 400 `wow.command.malformed`. A body its
 * command's constraints refuse is accepted by the fake and refused by the real peer (`wow.command.invalid`). Closing
 * it stops its port.
 */
class FakePeer internal constructor(
    val context: String,
    classLoader: ClassLoader,
    callers: Map<String, List<String>>,
) : AutoCloseable {
    private val contract: Manifest = contractOf(context, classLoader)
    private val commands: List<PeerCommand> = commandsOf(contract, context, classLoader)

    /** The statuses of the peer's errors, from its contract's tables, as its own routes answer them. */
    private val statuses = ErrorStatuses(contract)

    /** What each service may call, as the peer's internal port checks it: its `wow.callers.<service>.commands`. */
    private val permits = CallPermits(callers)
    private val lock = ReentrantLock()
    private val received = lock.newCondition()
    private val recorded = mutableListOf<PeerCall>()
    private val taken = mutableSetOf<PeerCall>()

    @Volatile
    private var rule: (PeerCall) -> PeerAnswer = { PeerAnswer.succeeded() }

    private val port = InternalPort.of(InternalPortSettings(0, LOOPBACK), routes()).apply { start() }

    /** The base URL of its internal port, which the server under test's `wow.peers.<context>.url` names. */
    val url: URI = URI.create("http://$LOOPBACK:${port.boundPort}")

    /** Every call it took, in order. */
    val calls: List<PeerCall> get() = lock.withLock { recorded.toList() }

    /**
     * Answers each call from now on as [rule] says: [PeerAnswer.succeeded], [PeerAnswer.rejected],
     * [PeerAnswer.failed] or [PeerAnswer.timedOut].
     */
    fun answer(rule: (PeerCall) -> PeerAnswer) {
        this.rule = rule
    }

    /**
     * The first call of a command of [type] that no call of this function returned yet, waited for at most [timeout];
     * fails when none comes. A test takes each call of a type in turn so.
     */
    fun called(type: Class<*>, timeout: Duration = EVENTUALLY_TIMEOUT): PeerCall {
        val deadline = TimeSource.Monotonic.markNow() + timeout
        lock.withLock {
            while (true) {
                recorded.firstOrNull { type.isInstance(it.command) && it !in taken }?.let { call ->
                    taken += call
                    return call
                }
                val left = -deadline.elapsedNow()
                if (!left.isPositive()) {
                    throw AssertionError("No call of ${type.simpleName} to $context in $timeout; took ${calls()}.")
                }
                received.await(left.inWholeNanoseconds, java.util.concurrent.TimeUnit.NANOSECONDS)
            }
        }
    }

    /** The first call of a command of [C] not returned yet, waited for at most [timeout]; see [called]. */
    inline fun <reified C : Any> called(
        timeout: Duration = EVENTUALLY_TIMEOUT
    ): PeerCall = called(C::class.java, timeout)

    override fun close() {
        port.stop()
    }

    override fun toString(): String = "FakePeer($context, $url)"

    private fun calls(): List<String> = recorded.map { it.commandType }

    private fun routes() = coRouter {
        commands.forEach { command ->
            command.manifest.routes.forEach { route ->
                (method(HttpMethod.valueOf(route.method.uppercase(Locale.ROOT))) and path(route.path)).invoke { request ->
                    handle(request, command)
                }
            }
        }
    }

    private suspend fun handle(request: ServerRequest, command: PeerCommand): ServerResponse {
        val headers = request.headers()
        // The service a request names, read as the peer's internal port reads it.
        val service = DeclaredServices.nameOf(request)
        val callHeader = headers.firstHeader(WowHeaders.CALL)?.trim()
        if (service == null || callHeader == null) {
            val detail = "A call names its service (${WowHeaders.SERVICE}) and its root command (${WowHeaders.CALL})."
            return statuses.problemOf(FrameworkCodes.AUTH_FORBIDDEN, detail).respond()
        }
        val root = try {
            CallHeaders.parse(callHeader)
        } catch (invalid: IllegalArgumentException) {
            return statuses.problemOf(
                FrameworkCodes.COMMAND_MALFORMED,
                invalid.message ?: "${WowHeaders.CALL} does not parse.",
            ).respond()
        }
        checkRequest(request, command, service)?.let { return it.respond() }
        val requestId = headers.firstHeader(WowHeaders.REQUEST_ID)?.trim()
        val body = request.awaitBodyOrNull<ByteArray>()?.takeIf { it.isNotEmpty() }
        // Read as the peer reads a body: refused when it is not JSON, gives a property twice, or does not read as its
        // command's class (a property the class lacks among the reasons). The command's constraints are not checked.
        val read = try {
            val tree: JsonNode = if (body == null) WowJson.mapper.createObjectNode() else STRICT.readTree(body)
            tree to command.type?.let { STRICT.forType(it).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES) }
                ?.readValue<Any>(tree)
        } catch (_: JacksonException) {
            return statuses.problemOf(FrameworkCodes.COMMAND_MALFORMED, "The body is not a ${command.typeName}.")
                .respond()
        }
        val (tree, decoded) = read
        val aggregateId = try {
            aggregateIdOf(request, command, tree, decoded)
        } catch (invalid: IllegalArgumentException) {
            // An id that is no string: the peer refuses the body as one that names no aggregate it can read.
            return statuses.problemOf(
                FrameworkCodes.COMMAND_MALFORMED,
                "The aggregate the body of ${command.typeName} names cannot be read: ${invalid.message}",
            ).respond()
        }
        val call = PeerCall(
            command = decoded ?: tree,
            commandType = command.typeName,
            ref = aggregateId?.let { command.aggregate.ref(root.tenantId, it) }
                ?: command.aggregate.unassigned(root.tenantId),
            service = service,
            requestId = requestId,
            call = root,
        )
        lock.withLock {
            recorded += call
            received.signalAll()
        }
        return rule(call).respond(call, command, statuses)
    }

    private fun checkRequest(request: ServerRequest, command: PeerCommand, service: String): Problem? {
        refuseQueryParameters(request)?.let { return it }
        val aggregate = command.aggregate
        permits.refusal(DeclaredServices.callerOf(service), aggregate.context, aggregate.name, command.manifest.name)
            ?.let { refusal ->
                // As the peer's CommandHandler refuses it, before the body is read; the call is not recorded.
                return Problem(
                    HttpStatus.FORBIDDEN.value(),
                    "The service may not call this command.",
                    refusal,
                    CallPermits.COMMAND_FORBIDDEN,
                )
            }
        checkJsonBody(request)?.let { return it }
        checkIfMatch(request, command)?.let { return it }
        val headers = request.headers()
        val scopeHeader = headers.header(WowHeaders.SCOPE).takeIf { it.isNotEmpty() }?.joinToString(", ") { it.trim() }
        if (scopeHeader != null) {
            try {
                ScopeHeader.parse(scopeHeader)
            } catch (invalid: IllegalArgumentException) {
                return statuses.problemOf(FrameworkCodes.REQUEST_MALFORMED, invalid.message!!)
            }
        }
        checkWait(request)?.let { return it }
        if (headers.firstHeader(WowHeaders.REQUEST_ID)?.isBlank() == true) {
            return statuses.problemOf(FrameworkCodes.COMMAND_MALFORMED, "A request id, when given, is not blank.")
        }
        if (scopeHeader != null) {
            return statuses.problemOf(
                FrameworkCodes.COMMAND_MALFORMED,
                "A call names its scope in the call, not in ${WowHeaders.SCOPE}.",
            )
        }
        return null
    }

    private fun refuseQueryParameters(request: ServerRequest): Problem? {
        val name = request.queryParams().keys.firstOrNull() ?: return null
        val detail = "'$name' is a query parameter, which no command route takes: a command reads its body and its " +
            "headers alone."
        return statuses.problemOf(FrameworkCodes.REQUEST_MALFORMED, detail)
            .copyWith(violations = listOf(Violation(name, FrameworkCodes.REQUEST_MALFORMED, detail)))
    }

    private fun checkJsonBody(request: ServerRequest): Problem? {
        val type = try {
            request.headers().contentType().orElse(null)
        } catch (_: InvalidMediaTypeException) {
            return Problem.ofStatus(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Content-Type does not parse.")
        }
        if (type == null) {
            val headers = request.headers()
            val length = headers.contentLength()
            val hasBody = (length.isPresent && length.asLong > 0) ||
                headers.header(HttpHeaders.TRANSFER_ENCODING).isNotEmpty()
            return if (request.method() == HttpMethod.POST || hasBody) {
                Problem.ofStatus(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                    "A command is sent with Content-Type application/json or application/*+json; none was given.",
                )
            } else {
                null
            }
        }
        val json = type.type == MediaType.APPLICATION_JSON.type &&
            (type.subtype == MediaType.APPLICATION_JSON.subtype || type.subtype.endsWith("+json"))
        return if (json) {
            null
        } else {
            Problem.ofStatus(
                HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                "A command is sent as application/json or application/*+json, not $type.",
            )
        }
    }

    private fun checkIfMatch(request: ServerRequest, command: PeerCommand): Problem? {
        val lines = request.headers().header(WowHeaders.IF_MATCH)
        if (lines.isEmpty()) {
            return null
        }
        if (command.manifest.name in SystemCommandGroups.OPERATIONAL) {
            return statuses.problemOf(
                FrameworkCodes.REQUEST_MALFORMED,
                "${command.manifest.name} takes no ${WowHeaders.IF_MATCH}: it acts on Wow's built-in " +
                    "${command.aggregate.name} aggregate, whose version no state read shows.",
            )
        }
        val value = lines.joinToString(", ") { it.trim() }
        val tags = parseEntityTags(value)
            ?: return statuses.problemOf(
                FrameworkCodes.REQUEST_MALFORMED,
                "If-Match is * or a list of entity tags, such as \"3\": '$value'.",
            )
        if (tags.isEmpty()) {
            return if (command.manifest.creation == Creation.REQUIRED) {
                val code = FrameworkCodes.AGGREGATE_VERSION_MISMATCH
                val status = statuses.status(code, command.aggregate.context, ifMatch = true)
                Problem(
                    status,
                    statuses.title(code, command.aggregate.context, status),
                    "If-Match: * names an aggregate that exists; this command creates one.",
                    code,
                )
            } else {
                null
            }
        }
        val versions = tags.mapNotNull { VERSION_TAG.matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }.toSet()
        return when (versions.size) {
            1 -> null
            0 -> statuses.problemOf(
                FrameworkCodes.REQUEST_MALFORMED,
                "If-Match names no version of the aggregate, as a strong tag such as \"3\" does: '$value'.",
            )
            else -> statuses.problemOf(
                FrameworkCodes.REQUEST_MALFORMED,
                "A command takes one expected version; If-Match names ${versions.sorted().joinToString()}.",
            )
        }
    }

    private fun checkWait(request: ServerRequest): Problem? {
        val headers = request.headers()
        val plan = headers.firstHeader(WowHeaders.WAIT)?.trim()
        val timeout = headers.firstHeader(WowHeaders.WAIT_TIMEOUT)?.trim()
        if (plan == null && timeout == null) {
            return null
        }
        return try {
            plan?.let(WaitHeader::parse)
            timeout?.let(WaitHeader::parseTimeout)
            null
        } catch (invalid: IllegalArgumentException) {
            statuses.problemOf(FrameworkCodes.WAIT_INVALID, invalid.message ?: "The wait does not parse.")
        }
    }

    /**
     * The aggregate [request] names: its path's id, else the one [command]'s contract reads from the body, from the
     * command [decoded], stored or computed (a body a node writes leaves a computed one out), else from the body's
     * JSON, [tree]. An [IllegalArgumentException] when the command's id is no string.
     */
    private fun aggregateIdOf(request: ServerRequest, command: PeerCommand, tree: JsonNode, decoded: Any?): String? =
        request.pathVariables()[ID] ?: command.manifest.idProperty?.let { property ->
            decoded?.let { BodyAggregateIds.ofCommand(it, property) }
                ?: (tree as? ObjectNode)?.get(property)?.takeIf { it.isString }?.asString()
        }

    /** A command of the peer's contract: its [manifest], its aggregate's [type] and its class, when it is on the class path. */
    internal class PeerCommand(val aggregate: AggregateType, val manifest: CommandManifest, val type: Class<*>?) {
        val typeName: String = "${aggregate.context}.${aggregate.name}.${manifest.name}"
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val ID = "id"

        /** Wow's JSON, refusing a property given twice in one object, as the peer's reader of a request does. */
        val STRICT: ObjectReader = WowJson.mapper.reader().with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)

        private const val TAG_SEPARATORS = " \t,"
        private val ENTITY_TAG = Regex("""(?:(W)/)?"([\x21\x23-\x7E\x80-\xFF]*)"[ \t]*""")
        private val VERSION_TAG = Regex("""(0|[1-9][0-9]{0,9})(-[0-9a-f]{16})?""")

        /**
         * Parses an RFC 9110 `If-Match` header: empty list for `*`, a non-empty list of strong tag values (with `""`
         * for weak tags, which name no version), or null when the header does not parse.
         */
        fun parseEntityTags(value: String): List<String>? {
            val trimmed = value.trim()
            if (trimmed == "*") return emptyList()
            val tags = ArrayList<String>()
            var i = 0
            while (i < trimmed.length) {
                while (i < trimmed.length && trimmed[i] in TAG_SEPARATORS) i++
                if (i >= trimmed.length) break
                val match = ENTITY_TAG.matchAt(trimmed, i) ?: return null
                tags += if (match.groupValues[1].isEmpty()) match.groupValues[2] else ""
                i = match.range.last + 1
                if (i < trimmed.length && trimmed[i] != ',') return null
            }
            return tags.takeIf { it.isNotEmpty() }
        }

        /** The contract on [classLoader] that declares [context]; refused when none does. */
        fun contractOf(context: String, classLoader: ClassLoader): Manifest {
            // A peer's api jar is built by the peer's Wow, which may be a minor ahead: what it holds unknown is logged.
            val contracts = ClassPathContracts.load(classLoader, { contractsLogger.warn(it) }) {
                WowJson.mapper.readValue(it, Map::class.java)
            }
            return checkNotNull(contracts.map { it.manifest }.firstOrNull { it.contexts.any { it.name == context } }) {
                "No contract on the class path declares the context $context: the test depends on its api module."
            }
        }

        /** The commands [contract] declares for [context], each with its class on [classLoader] when it is there. */
        fun commandsOf(contract: Manifest, context: String, classLoader: ClassLoader): List<PeerCommand> =
            contract.contexts.filter { it.name == context }.flatMap { ctx ->
                val aggregateCommands = ctx.aggregates.flatMap { aggregate ->
                    aggregate.commands.map { command ->
                        PeerCommand(
                            AggregateType(context, aggregate.name),
                            command,
                            classOf(command.schema, contract.defs, classLoader),
                        )
                    }
                }
                val jobCommands = ctx.commands.map { command ->
                    PeerCommand(
                        ScheduleJobs.typeOf(context),
                        command,
                        classOf(command.schema, contract.defs, classLoader) ?: ScheduleJobs.COMMANDS[command.name],
                    )
                }
                aggregateCommands + jobCommands
            }

        fun classOf(schema: String, defs: Map<String, Any?>, classLoader: ClassLoader): Class<*>? {
            val binary = schemaClassName(schema, defs) ?: return null
            return try {
                Class.forName(binary, false, classLoader)
            } catch (_: ClassNotFoundException) {
                null
            }
        }
    }
}

/**
 * A call a [FakePeer] took: the [command] it sends, decoded to its class when the class path has it (else its JSON),
 * by its [commandType] (`context.aggregate.Command`), the aggregate it goes to ([ref]: its type, the tenant the call
 * acts in and the id it names, its route's or its body's id property; unassigned, [AggregateRef.isAssigned] false, for
 * a creation that names none), the [service] that sent it (`Wow-Service`), its [requestId], and the root command it
 * acts for ([call], `Wow-Call`): its tenant, scope and operator.
 */
class PeerCall internal constructor(
    val command: Any,
    val commandType: String,
    val ref: AggregateRef,
    val service: String,
    val requestId: String?,
    val call: CallContext,
) {
    /** The scope the call acts in: the root command's owner and space. */
    val scope: Scope get() = call.scope

    /** Who the root command acts for; null for an anonymous one. */
    val operator: Operator? get() = call.operator

    override fun toString(): String = "PeerCall($commandType, $ref, $service, $call)"
}

/**
 * How a [FakePeer] answers a call ([FakePeer.answer]): it [succeeded] (the default), was [rejected], [failed] or
 * [timedOut]. A problem is the one the peer's own routes answer: its status from the peer's contract (a code its error
 * tables declare takes their status, an undeclared domain rejection 422), its title, its result and what a retry may
 * do, as the error catalog says of its code.
 */
class PeerAnswer private constructor(
    private val id: String?,
    private val version: Int,
    private val code: String?,
    private val message: String?,
    private val status: Int?,
    private val results: Map<String, Any> = emptyMap(),
    private val violations: List<Violation> = emptyList(),
    private val extensions: Map<String, Any?> = emptyMap(),
    /** Whether the answer is a problem by [code] alone, the command reaching no result: a failure, not a rejection. */
    private val failure: Boolean = false,
) {
    internal suspend fun respond(
        call: PeerCall,
        command: FakePeer.PeerCommand,
        statuses: ErrorStatuses
    ): ServerResponse {
        val type = command.aggregate
        if (failure) {
            return statuses.problemOf(checkNotNull(code), message.orEmpty(), type.context).respond()
        }
        val named = call.ref.id.takeIf { call.ref.isAssigned }
        val ref = type.ref(call.ref.tenantId, id ?: named ?: GlobalIdGenerator.UUID_V7.next())
        val function = FunctionInfo.of(FunctionKind.COMMAND, type.context, type.name, command.manifest.name)
        val requestId = call.requestId ?: call.call.commandId
        // A caller's request is a root of its own, with no causation (#7692).
        val correlationId = call.call.causation?.correlationId ?: call.call.commandId
        val signalTime = System.currentTimeMillis()
        val hop = Hop.committed(type.context)
        if (code == null) {
            val result = CommandResult.succeeded(
                call.call.commandId,
                requestId,
                correlationId,
                ref,
                hop,
                function,
                version,
                signalTime,
            ).copyWith(results = results)
            return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValueAndAwait(WowJson.mapper.writeValueAsBytes(result))
        }
        val error = ErrorInfo.of(code, message.orEmpty(), violations, extensions)
        val result = CommandResult.rejected(
            call.call.commandId, requestId, correlationId, ref, hop, function, null, error, signalTime,
        )
        val problem = statuses.problemOf(result)
        return (status?.let { problem.copyWith(status = it) } ?: problem).respond()
    }

    companion object {
        /**
         * The command committed at [version], to the aggregate [id]: the call's own by default, else a new one, as a
         * creation that names none gets; with the values its decision answered ([results]), which the caller reads
         * from [CommandResult.results].
         */
        @JvmStatic
        @JvmOverloads
        fun succeeded(id: String? = null, version: Int = 1, results: Map<String, Any> = emptyMap()): PeerAnswer =
            PeerAnswer(id, version, null, null, null, results = results)

        /**
         * The peer's aggregate rejected the command with the error [code] and [message], answered with the status the
         * peer's contract gives the code, or [status] when given; naming the fields the command broke ([violations])
         * and the rejection's structured [extensions], which the caller reads from its `CommandRejectedException`.
         */
        @JvmStatic
        @JvmOverloads
        fun rejected(
            code: String,
            message: String = code,
            status: Int? = null,
            violations: List<Violation> = emptyList(),
            extensions: Map<String, Any?> = emptyMap(),
        ): PeerAnswer = PeerAnswer(null, 0, code, message, status, violations = violations, extensions = extensions)

        /**
         * The peer's node failed the call for a reason of its own, the error catalog's [code] (`wow.storage.unavailable`,
         * `wow.command.busy`, ...), said as [message]: answered with the code's status and what a retry may do, as the
         * peer's node answers it, which the caller gets as a `WowProblemException`. A domain's code is a rejection
         * ([rejected]), not a failure: it is refused.
         */
        @JvmStatic
        @JvmOverloads
        fun failed(code: String, message: String = code): PeerAnswer {
            require(code in FrameworkErrors.BY_CODE) {
                "$code is no code of the error catalog: a peer's node fails with one, and a domain's code is rejected."
            }
            return PeerAnswer(null, 0, code, message, null, failure = true)
        }

        /**
         * The peer's node waited for the commit past its timeout: 504 `wow.wait.timeout`, whether the command
         * committed unknown, which the caller may send again with the same request id.
         */
        @JvmStatic
        fun timedOut(): PeerAnswer =
            failed(FrameworkCodes.WAIT_TIMEOUT, "The call's commit was not seen within the wait timeout.")
    }
}

/** The notices of the contracts on a test's class path, a peer's newer than this reader among them. */
private val contractsLogger = LoggerFactory.getLogger(FakePeer::class.java)
