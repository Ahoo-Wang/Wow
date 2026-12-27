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

package me.ahoo.wow.http.problem

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.problem.ProblemMapper
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.client.Problems
import me.ahoo.wow.http.CART_EMPTY
import me.ahoo.wow.http.CONTEXT
import me.ahoo.wow.http.TENANT
import me.ahoo.wow.http.cartManifest
import me.ahoo.wow.http.cartType
import me.ahoo.wow.spi.RepeatedWarnings
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import org.springframework.core.DefaultParameterNameDiscoverer
import org.springframework.core.MethodParameter
import org.springframework.core.codec.DecodingException
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.server.MissingRequestValueException
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebInputException
import reactor.netty.channel.AbortedException
import java.net.http.HttpHeaders
import java.util.concurrent.CompletionException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * #6510: the one step the routes take for a failure that is none of their own: what the framework knows, then the
 * application's mappers in order, checked, then the branch's answer to an unexpected failure.
 */
@Suppress("LargeClass")
class FailureProblemsTest {
    class UpstreamException(cause: Throwable? = null) : RuntimeException("The catalog did not answer.", cause)

    /** The failures each mapper was asked about, by its name. */
    private val asked = mutableListOf<String>()

    private fun mapper(name: String, answer: (Exception) -> WowProblemException?) = ProblemMapper { failure ->
        asked += "$name:${failure.javaClass.simpleName}"
        answer(failure)
    }

    private fun upstream(
        code: String = UPSTREAM,
        status: Int = 502,
        result: CommandResult? = null,
    ) = mapper(code) { failure ->
        (failure as? UpstreamException)?.let {
            WowProblemException(
                code,
                status,
                RetryAdvice.SAME_REQUEST,
                3.seconds,
                "The catalog did not answer.",
                result
            )
        }
    }

    private val statuses = ErrorStatuses(cartManifest())

    private fun problems(vararg mappers: ProblemMapper, statuses: ErrorStatuses = this.statuses) =
        FailureProblems.of(cartManifest(), statuses, mappers.toList())

    private val rejection = CommandResult(
        commandId = "c",
        requestId = "r",
        correlationId = "c",
        ref = cartType.ref(TENANT, "c-1"),
        hop = Hop.committed(CONTEXT),
        function = FunctionInfo(FunctionKind.COMMAND, CONTEXT, "cart", "Checkout"),
        status = CommandResult.Status.REJECTED,
        error = ErrorInfo(CART_EMPTY, "The cart is empty."),
        signalTime = 1,
    )

    @Test
    fun `the first mapper that gives a problem answers it, after one that throws and one that does not know it`() {
        val broken = mapper("broken") { error("A defect of the mapper.") }
        val other = mapper("other") { null }
        val problem = problems(broken, other, upstream(), upstream(code = "$CONTEXT.later"))
            .problemOf(UpstreamException())
        problem.status.assert().isEqualTo(502)
        problem.code.assert().isEqualTo(UPSTREAM)
        problem.detail.assert().isEqualTo("The catalog did not answer.")
        problem.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
        problem.retryAfterHeader.assert().isEqualTo(3L)
        asked.assert().containsExactly(
            "broken:UpstreamException",
            "other:UpstreamException",
            "$UPSTREAM:UpstreamException",
        )
    }

    /**
     * A mapper throwing a non-fatal [Error] gives no opinion so the next mapper or default problem answers; a fatal
     * [OutOfMemoryError] escapes; WARN logs are value-free and rate-limited per mapper class (#8180).
     */
    @Test
    fun `a mapper throwing a non-fatal Error gives no opinion while fatal Errors escape`() {
        val nonFatals = listOf<Throwable>(
            NotImplementedError("mapper-secret-todo"),
            StackOverflowError("mapper-secret-stack"),
            LinkageError("mapper-secret-linkage"),
        )
        nonFatals.forEach { err ->
            val erring = mapper("erring") { throw err }
            val problem = problems(erring, upstream()).problemOf(UpstreamException())
            problem.status.assert().isEqualTo(502)
            problem.code.assert().isEqualTo(UPSTREAM)
        }
        val fatal = mapper("fatal") { throw OutOfMemoryError("heap") }
        assertThrows<OutOfMemoryError> { problems(fatal, upstream()).problemOf(UpstreamException()) }
    }

    @Test
    fun `a fatal error below what a mapper threw escapes, any other failure gives no opinion (#11233)`() {
        val fatal = OutOfMemoryError("heap")
        listOf(
            IllegalStateException("The mapper broke.", fatal),
            IllegalStateException("The mapper broke.").apply { addSuppressed(fatal) },
        ).forEach { failure ->
            val breaking = mapper("breaking") { throw failure }
            assertThrows<OutOfMemoryError> { problems(breaking, upstream()).problemOf(UpstreamException()) }
                .assert().isSameAs(fatal)
        }
        listOf(
            IllegalStateException("The mapper broke.", StackOverflowError()),
            CancellationException("The mapper's own read was cancelled.", fatal),
        ).forEach { failure ->
            val breaking = mapper("breaking") { throw failure }
            problems(breaking, upstream()).problemOf(UpstreamException()).code.assert().isEqualTo(UPSTREAM)
        }
    }

    @Test
    fun `a failing mapper logs value-free and rate-limited warnings per mapper class (#8180)`() {
        val clock = TestTimeSource()
        val failingMapper = ProblemMapper { throw IllegalStateException("mapper-secret-value") }
        val rateLimited = FailureProblems(
            statuses,
            listOf(failingMapper, upstream()),
            setOf(UPSTREAM),
            RepeatedWarnings(1.minutes, clock),
        )
        val secretFailure = IllegalStateException("original-secret-value", UpstreamException())
        val events = logged {
            repeat(4) { rateLimited.problemOf(secretFailure).code.assert().isEqualTo(UPSTREAM) }
            clock += 1.minutes
            rateLimited.problemOf(secretFailure).code.assert().isEqualTo(UPSTREAM)
        }
        val warns = events.filter { it.level == Level.WARN && "failed with" in it.formattedMessage }
        warns.assert().hasSize(2)
        warns.forEach { event ->
            event.formattedMessage.assert()
                .contains(failingMapper.javaClass.name, IllegalStateException::class.java.name, " at ")
                .doesNotContain("mapper-secret-value", "original-secret-value")
        }
        // 4 calls x 2 causes (outer + UpstreamException) = 8 failures before window elapsed: 1 logged, 7 held back.
        warns.last().formattedMessage.assert().contains("(7 more since the last warning)")
    }

    @Test
    fun `the mappers are asked of the failure, then of each of its causes`() {
        val problem = problems(upstream()).problemOf(IllegalStateException("Wrapped.", UpstreamException()))
        problem.code.assert().isEqualTo(UPSTREAM)
        asked.assert().containsExactly("$UPSTREAM:IllegalStateException", "$UPSTREAM:UpstreamException")
    }

    @Test
    fun `a cancellation or an error among the causes is never a mapper's`() {
        val everything = mapper("everything") { WowProblemException(CLAIMED, 418, RetryAdvice.NONE, null, "Claimed.") }
        problems(everything).problemOf(AssertionError("A JVM error.")).status.assert().isEqualTo(500)
        problems(everything).problemOf(CancellationException("Cancelled.")).status.assert().isEqualTo(500)
        asked.assert().isEmpty()
    }

    @Test
    fun `a mapped problem with a reserved code, 401, a status outside 4xx and 5xx or a result is answered as unmapped`() {
        val refused = listOf(
            upstream(code = FrameworkCodes.COMMAND_BUSY),
            upstream(status = 401),
            upstream(status = 399),
            upstream(status = 600),
            upstream(result = rejection),
        )
        refused.forEach { mapper ->
            // The next mapper is not asked: the failure is no mapper's.
            val problem = problems(mapper, upstream(code = "$CONTEXT.later")).problemOf(UpstreamException())
            problem.status.assert().isEqualTo(500)
            problem.code.assert().isNull()
            problem.detail.assert().isEqualTo("The request failed with an unexpected error.")
        }
        asked.none { it.startsWith("$CONTEXT.later") }.assert().isTrue()
        // The same refusal again answers alike, logged once.
        val unauthorized = problems(upstream(status = 401))
        repeat(2) { unauthorized.problemOf(UpstreamException()).status.assert().isEqualTo(500) }
    }

    @Test
    fun `the status the host configures for a mapped code wins, and a code no catalog lists is answered all the same`() {
        val configured = ErrorStatuses(cartManifest(), mapOf(UPSTREAM to 504))
        problems(upstream(), statuses = configured).problemOf(UpstreamException()).status.assert().isEqualTo(504)
        val listed = problems(upstream(code = CART_EMPTY, status = 409)).problemOf(UpstreamException(), CONTEXT)
        listed.status.assert().isEqualTo(409)
        // A 4xx and a code its context lists: titled by it.
        listed.title.assert().isEqualTo(statuses.title(CART_EMPTY, CONTEXT, 409))
        FailureProblems(statuses, listOf(upstream())).problemOf(UpstreamException()).code.assert().isEqualTo(UPSTREAM)
    }

    @Test
    fun `what the framework knows comes before the mappers`() {
        val everything = mapper("everything") { WowProblemException(CLAIMED, 418, RetryAdvice.NONE, null, "Claimed.") }
        val problems = problems(everything)
        problems.problemOf(ProblemException(Problem.ofStatus(HttpStatus.NOT_FOUND))).status.assert().isEqualTo(404)
        problems.problemOf(CommandRejectedException(rejection)).code.assert().isEqualTo(CART_EMPTY)
        problems.problemOf(WowProblemException(IDP_DOWN, 503, RetryAdvice.NONE, null, "Down.")).code.assert()
            .isEqualTo(IDP_DOWN)
        val forbidden = problems.problemOf(ResponseStatusException(HttpStatus.FORBIDDEN, "Not yours."))
        forbidden.status.assert().isEqualTo(403)
        forbidden.detail.assert().isEqualTo("Not yours.")
        val unavailable = problems.problemOf(ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "secret"))
        unavailable.detail.assert().isNull()
        val wrapped = IllegalStateException(
            "Wrapped.",
            StorageUnavailableException("The Elasticsearch index [wow_orders_v1] has no active primary shard yet."),
        )
        val down = problems.problemOf(wrapped)
        down.code.assert().isEqualTo(FrameworkCodes.STORAGE_UNAVAILABLE)
        down.detail.assert().isEqualTo("The storage is unavailable.")
        down.detail.assert().doesNotContain("wow_orders_v1")
        val hintedBusy = problems.problemOf(
            IllegalStateException("Wrapped.", StorageBusyException("overloaded", retryAfter = 3.seconds)),
        )
        hintedBusy.code.assert().isEqualTo(FrameworkCodes.STORAGE_UNAVAILABLE)
        hintedBusy.retryAfter.assert().isEqualTo(3.seconds)
        hintedBusy.retryAfterHeader.assert().isEqualTo(3L)
        problems.problemOf(StorageBusyException("overloaded", retryAfter = 50.milliseconds))
            .retryAfterHeader.assert().isEqualTo(1L)
        val zeroHintBusy = problems.problemOf(StorageBusyException("overloaded", retryAfter = Duration.ZERO))
        zeroHintBusy.retryAfter.assert().isEqualTo(down.retryAfter)
        zeroHintBusy.retryAfterHeader.assert().isEqualTo(down.retryAfterHeader)
        val subMsHintBusy = problems.problemOf(StorageBusyException("overloaded", retryAfter = 500.microseconds))
        subMsHintBusy.retryAfter.assert().isEqualTo(down.retryAfter)
        val unhintedBusy = problems.problemOf(StorageBusyException("overloaded"))
        unhintedBusy.code.assert().isEqualTo(FrameworkCodes.STORAGE_UNAVAILABLE)
        unhintedBusy.retryAfter.assert().isEqualTo(down.retryAfter)
        problems.problemOf(DataBufferLimitException("Too large.")).status.assert().isEqualTo(413)
        asked.assert().isEmpty()
    }

    private fun relayedProblem(
        code: String,
        status: Int,
        message: String,
        retry: RetryAdvice = RetryAdvice.NONE,
        result: CommandResult? = null,
    ) = WowProblemException(code, status, retry, null, message, result, cause = null, violations = emptyList(), relayed = true, challenges = emptyList())

    @Test
    fun `a failure of the framework's own is never offered to a mapper, even as the cause of another`() {
        // Claims whatever it is asked about but the wrapper an async boundary puts around a failure.
        val claiming = mapper("claiming") { failure ->
            val claimed = WowProblemException(CLAIMED, 418, RetryAdvice.NONE, null, "Claimed.")
            claimed.takeUnless { failure is CompletionException }
        }
        val problems = problems(claiming)
        val unauthenticated = ProblemException(
            statuses.problemOf(FrameworkCodes.AUTH_UNAUTHENTICATED, "No credentials accepted here."),
        )
        val wrapped = listOf(
            unauthenticated,
            WowProblemException(IDP_DOWN, 503, RetryAdvice.NONE, null, "Down."),
            relayedProblem(FrameworkCodes.AUTH_UNAUTHENTICATED, 401, "No service header."),
            CommandRejectedException(rejection),
        ).map { CompletionException(it) }
        val events = logged {
            wrapped.forEach { failure ->
                // Answered as today, as no mapper's: a 500 that says nothing.
                val problem = problems.problemOf(failure)
                problem.status.assert().isEqualTo(500)
                problem.code.assert().isNull()
            }
        }
        events.none { "A peer refused this service" in it.formattedMessage }.assert().isTrue()
        asked.assert().containsOnly("claiming:CompletionException")
        asked.size.assert().isEqualTo(4)
    }

    @Test
    fun `a peer refusal of the calling service is answered 502 with fixed detail and logged (#7791)`() {
        val problems = problems()
        val peerRefusals = listOf(
            relayedProblem(
                FrameworkCodes.CALL_COMMAND_FORBIDDEN,
                403,
                "Service basket may not call ordering.CreateOrder; list it in wow.callers.basket.commands.",
            ),
            relayedProblem(FrameworkCodes.AUTH_UNAUTHENTICATED, 401, "Missing Wow-Service credential."),
            relayedProblem(FrameworkCodes.AUTH_FORBIDDEN, 403, "Caller forbidden on peer."),
            relayedProblem("http.401", 401, "Proxy 401 page."),
        )
        val events = logged {
            peerRefusals.forEach { failure ->
                val problem = problems.problemOf(failure, CONTEXT)
                problem.status.assert().describedAs(failure.code).isEqualTo(502)
                problem.code.assert().isNull()
                problem.detail.assert().isEqualTo("A downstream service refused the request.")
                problem.detail.assert().doesNotContain("wow.callers", "basket", "Proxy", "Missing")
            }
        }
        events.filter { it.level == Level.ERROR && "A peer refused this service" in it.formattedMessage }
            .assert().hasSize(peerRefusals.size)
        // A domain 403 or a 503 wow.auth.unavailable stays relayed as it is.
        val domainForbidden = problems.problemOf(relayedProblem("shop.order.locked", 403, "Order is locked."), CONTEXT)
        domainForbidden.status.assert().isEqualTo(403)
        domainForbidden.code.assert().isEqualTo("shop.order.locked")
        domainForbidden.detail.assert().isEqualTo("Order is locked.")
        val authDown = problems.problemOf(
            relayedProblem(FrameworkCodes.AUTH_UNAVAILABLE, 503, "Auth down.", retry = RetryAdvice.NEW_REQUEST),
            CONTEXT,
        )
        authDown.status.assert().isEqualTo(503)
        authDown.code.assert().isEqualTo(FrameworkCodes.AUTH_UNAVAILABLE)
    }

    @Test
    fun `a gateway's own code in a peer's answer is passed on as its status, never as a code of Wow's (#10541)`() {
        // As the client reads it: beside a Wow type or a retry, the caller would take it for this service's decision.
        val headers = HttpHeaders.of(emptyMap()) { _, _ -> true }
        val answered = Problems.read(400, headers, """{"code":"Request.Invalid"}""".toByteArray())
        val body = problems().problemOf(answered.exception("The command"), CONTEXT).body().decodeToString()
        body.assert().contains(""""code":"http.400"""", "Request.Invalid")
        body.assert().doesNotContain("urn:wow:error:Request.Invalid", """"code":"Request.Invalid"""")
    }

    @Test
    fun `a local 401 or 403 WowProblemException passes through with its own status instead of 502`() {
        val problems = problems()
        val localProblems = listOf(
            WowProblemException(
                FrameworkCodes.AUTH_UNAUTHENTICATED,
                401,
                RetryAdvice.NONE,
                null,
                "Invalid username or password.",
            ),
            WowProblemException(
                "iam.auth.invalid-credentials",
                401,
                RetryAdvice.NONE,
                null,
                "The credentials were rejected.",
            ),
            WowProblemException(
                FrameworkCodes.AUTH_FORBIDDEN,
                403,
                RetryAdvice.NONE,
                null,
                "Caller is not permitted.",
            ),
            WowProblemException(
                FrameworkCodes.CALL_COMMAND_FORBIDDEN,
                403,
                RetryAdvice.NONE,
                null,
                "Caller cannot invoke command.",
            ),
        )
        val events = logged {
            localProblems.forEach { failure ->
                val problem = problems.problemOf(failure, CONTEXT)
                problem.status.assert().describedAs(failure.code).isEqualTo(failure.status)
                problem.code.assert().isEqualTo(failure.code)
                problem.detail.assert().isEqualTo(failure.message)
            }
        }
        events.none { "A peer refused this service" in it.formattedMessage }.assert().isTrue()
    }

    @Test
    fun `a relayed command's 403 wow auth forbidden passes through while wow call stays 502 (#7791)`() {
        val problems = problems()
        val callerForbiddenResult = CommandResult(
            commandId = "c",
            requestId = "r",
            correlationId = "c",
            ref = cartType.ref(TENANT, "c-1"),
            hop = Hop.committed(CONTEXT),
            function = FunctionInfo(FunctionKind.COMMAND, CONTEXT, "cart", "Checkout"),
            status = CommandResult.Status.REJECTED,
            error = ErrorInfo(FrameworkCodes.AUTH_FORBIDDEN, "mary may not check out."),
            signalTime = 1,
        )
        val callerForbidden = problems.problemOf(
            relayedProblem(
                FrameworkCodes.AUTH_FORBIDDEN,
                403,
                "mary may not check out.",
                result = callerForbiddenResult,
            ),
            CONTEXT,
        )
        callerForbidden.status.assert().isEqualTo(403)
        callerForbidden.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        callerForbidden.detail.assert().isEqualTo("mary may not check out.")
        callerForbidden.result.assert().isEqualTo(callerForbiddenResult)
        val callForbiddenWithResult = problems.problemOf(
            relayedProblem(
                FrameworkCodes.CALL_COMMAND_FORBIDDEN,
                403,
                "Service basket may not call Checkout.",
                result = callerForbiddenResult,
            ),
            CONTEXT,
        )
        callForbiddenWithResult.status.assert().isEqualTo(502)
        callForbiddenWithResult.code.assert().isNull()
        callForbiddenWithResult.detail.assert().isEqualTo("A downstream service refused the request.")
    }

    @Test
    fun `the application's own exception that wraps a Wow problem is mapped by the outer one`() {
        val problem = problems(upstream()).problemOf(
            UpstreamException(WowProblemException(IDP_DOWN, 503, RetryAdvice.NONE, null, "Down.")),
        )
        problem.code.assert().isEqualTo(UPSTREAM)
        problem.status.assert().isEqualTo(502)
        asked.assert().containsExactly("$UPSTREAM:UpstreamException")
    }

    @Test
    fun `what is logged once is remembered for a bounded number of codes, the bound said once`() {
        val events = logged {
            // A mapper that builds its codes from a downstream system's.
            val downstream = mapper("downstream") { failure ->
                WowProblemException("pay.${failure.message}", 502, RetryAdvice.NONE, null, "The payment failed.")
            }
            val problems = problems(downstream)
            repeat(FailureProblems.MAX_LOGGED + 10) { problems.problemOf(IllegalStateException("code-$it")) }
            // Logged once already: not again.
            problems.problemOf(IllegalStateException("code-0"))
            // And one whose codes the framework reserves, each refused.
            val reserving = mapper("reserved") { failure ->
                WowProblemException("wow.${failure.message}", 502, RetryAdvice.NONE, null, "No.")
            }
            val reserved = problems(reserving)
            repeat(FailureProblems.MAX_LOGGED + 10) { reserved.problemOf(IllegalStateException("code-$it")) }
        }
        events.count { it.level == Level.WARN && "no context's errors" in it.formattedMessage }.assert()
            .isEqualTo(FailureProblems.MAX_LOGGED)
        events.count { it.level == Level.ERROR && "a code the framework reserves" in it.formattedMessage }.assert()
            .isEqualTo(FailureProblems.MAX_LOGGED)
        events.count { "further ones are not logged" in it.formattedMessage }.assert().isEqualTo(2)
    }

    @Test
    fun `a mapped problem is logged at the level of the status answered, the host's when it configures one`() {
        val configured = ErrorStatuses(cartManifest(), mapOf(UPSTREAM to 404, CART_EMPTY to 503))
        val events = logged {
            problems(upstream(), statuses = configured).problemOf(UpstreamException())
            problems(upstream(code = CART_EMPTY, status = 409), statuses = configured).problemOf(UpstreamException())
        }
        val answered = events.filter { "answered" in it.formattedMessage && "A request failed" in it.formattedMessage }
        answered.single { UPSTREAM in it.formattedMessage }.level.assert().isEqualTo(Level.DEBUG)
        answered.single { CART_EMPTY in it.formattedMessage }.level.assert().isEqualTo(Level.WARN)
    }

    @Test
    fun `a connection closed before its request was answered is a 400 logged at debug, offered to no mapper`() {
        // A client that went away, or a body that stalled past the read timeout: Reactor Netty's AbortedException.
        lateinit var problem: Problem
        val events = logged {
            problem = problems(mapper("everything") { error("asked") })
                .problemOf(AbortedException("Connection has been closed"))
        }
        problem.status.assert().isEqualTo(400)
        problem.detail.assert().isEqualTo("The connection closed before the request was answered.")
        events.single().level.assert().isEqualTo(Level.DEBUG)
        asked.assert().isEmpty()
    }

    /** The events [FailureProblems] logs while [block] runs, at debug and above. */
    private fun logged(block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(FailureProblems::class.java.name) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val level = logger.level
        logger.level = Level.DEBUG
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
            logger.level = level
        }
        return appender.list
    }

    @Test
    fun `a request that cannot be read is wow-request-malformed naming the parameter or the body (#6591)`() {
        val everything = mapper("everything") { WowProblemException(CLAIMED, 418, RetryAdvice.NONE, null, "Claimed.") }
        val problems = problems(everything)
        // A header is named as the request names it, not as the parameter that reads it.
        val missing = MissingRequestValueException("X-Tenant", String::class.java, "header", parameter(1))
        problems.problemOf(missing).assertMalformed("X-Tenant", "Required header 'X-Tenant' is not present.")
        val mistyped = ServerWebInputException("Type mismatch.", parameter(1), IllegalArgumentException())
        problems.problemOf(mistyped).assertMalformed("n", "Type mismatch.")
        val annotatedBody = ServerWebInputException("Failed to read HTTP message", parameter(0))
        problems.problemOf(annotatedBody).assertMalformed(FailureProblems.BODY, "Failed to read HTTP message")
        val functionalBody = unnamedInput("Failed to read HTTP message", DecodingException("Bad JSON."))
        problems.problemOf(functionalBody).assertMalformed(FailureProblems.BODY, "Failed to read HTTP message")
        // A mapper is never offered one, not even wrapped.
        problems.problemOf(IllegalStateException("Wrapped.", mistyped)).status.assert().isEqualTo(418)
        asked.assert().containsExactly("everything:IllegalStateException")
    }

    @Test
    fun `a request that cannot be read and names nothing is wow-request-malformed without a violation`() {
        // A parameter of a class compiled without its names (the JDK's): Spring cannot name it.
        val substring = String::class.java.getMethod("substring", Int::class.javaPrimitiveType)
        val unnamedParameter = MethodParameter(substring, 0)
        val unnamed = problems().problemOf(ServerWebInputException("Type mismatch.", unnamedParameter))
        unnamed.code.assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
        unnamed.violations.assert().isEmpty()
        val bare = problems().problemOf(ServerWebInputException("Not this way."))
        bare.code.assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
        bare.detail.assert().isEqualTo("Not this way.")
        bare.violations.assert().isEmpty()
    }

    @Test
    fun `a body too large to read is 413, not malformed`() {
        val tooLarge = unnamedInput("Failed to read HTTP message", DataBufferLimitException("Big."))
        problems().problemOf(tooLarge).status.assert().isEqualTo(413)
    }

    private fun Problem.assertMalformed(path: String, detail: String) {
        status.assert().isEqualTo(400)
        code.assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
        this.detail.assert().isEqualTo(detail)
        violations.assert().containsExactly(Violation.of(path, FrameworkCodes.REQUEST_MALFORMED, detail))
    }

    /** A request that cannot be read with no parameter, as a functional route's body decoding gives one. */
    private fun unnamedInput(reason: String, cause: Throwable): ServerWebInputException =
        ServerWebInputException::class.java
            .getConstructor(String::class.java, MethodParameter::class.java, Throwable::class.java)
            .newInstance(reason, null, cause)

    /** The [index]th parameter of [Routes.route]: its body `item`, then `n`, its name discovered as Spring does. */
    private fun parameter(index: Int): MethodParameter {
        val method = Routes::class.java.getMethod("route", String::class.java, Int::class.javaPrimitiveType)
        return MethodParameter(method, index).apply { initParameterNameDiscovery(DefaultParameterNameDiscoverer()) }
    }

    /** An annotated route: its body, and a parameter. */
    class Routes {
        @Suppress("UNUSED_PARAMETER", "FunctionOnlyReturningConstant")
        fun route(@RequestBody item: String, @RequestParam n: Int): String = "routed"
    }

    @Test
    fun `a Wow problem's violations are its problem's, a relayed answer's and a mapped one's alike`() {
        val refused = listOf(Violation.of("name", "not-blank", "must not be blank"))
        val relayed =
            WowProblemException(
                FrameworkCodes.REQUEST_INVALID,
                400,
                RetryAdvice.NONE,
                null,
                "Invalid.",
                violations = refused
            )
        problems().problemOf(relayed).violations.assert().isEqualTo(refused)
        val mapping = mapper("mapping") { failure ->
            (failure as? UpstreamException)?.let {
                WowProblemException(
                    UPSTREAM,
                    422,
                    RetryAdvice.NONE,
                    null,
                    "The catalog refused it.",
                    violations = refused
                )
            }
        }
        problems(mapping).problemOf(UpstreamException()).violations.assert().isEqualTo(refused)
        // A rejection's own violations, when the exception names none.
        val rejected = CommandResult(
            commandId = "c",
            requestId = "r",
            correlationId = "c",
            ref = cartType.ref(TENANT, "c-1"),
            hop = Hop.committed(CONTEXT),
            function = FunctionInfo(FunctionKind.COMMAND, CONTEXT, "cart", "AddItem"),
            status = CommandResult.Status.FAILED,
            error = ErrorInfo(FrameworkCodes.COMMAND_INVALID, "Invalid.", violations = refused),
            signalTime = 1,
        )
        val withResult =
            WowProblemException(FrameworkCodes.COMMAND_INVALID, 400, RetryAdvice.NONE, null, "Invalid.", rejected)
        problems().problemOf(withResult).violations.assert().isEqualTo(refused)
    }

    @Test
    fun `a failure nothing knows is the branch's own answer, by default a 500 that says nothing`() {
        val failure = IllegalStateException("secret jdbc:postgresql://db-internal:5432")
        val silent = problems().problemOf(failure)
        silent.status.assert().isEqualTo(500)
        silent.code.assert().isNull()
        silent.detail.assert().isEqualTo("The request failed with an unexpected error.")
        val own = problems(upstream()).problemOf(failure, CONTEXT) {
            Problem.ofStatus(HttpStatus.BAD_GATEWAY, it.javaClass.simpleName)
        }
        own.status.assert().isEqualTo(502)
        own.detail.assert().isEqualTo("IllegalStateException")
    }

    @Test
    fun `all FailureProblems log lines are value-free across storage, relayed, mapped, mapper, closed, and unexpected failures`() {
        val marker = "SECRET-MARKER-99421"
        val handler = problems(
            ProblemMapper { throw IllegalStateException("mapper-$marker") },
            ProblemMapper { (it as? UpstreamException)?.let { simpleProblem(UPSTREAM, 502, "mapped-5xx") } },
            ProblemMapper { (it as? IllegalArgumentException)?.let { simpleProblem(CLAIMED, 422, "mapped-4xx") } },
            ProblemMapper {
                (it as? UnsupportedOperationException)?.let { simpleProblem(FrameworkCodes.COMMAND_BUSY, 429, "busy") }
            },
        )
        val events = captureFailureLogs {
            handler.problemOf(StorageUnavailableException("store-$marker"))
            handler.problemOf(IllegalStateException("unexpected-$marker"))
            handler.problemOf(relayedProblem(FrameworkCodes.AUTH_FORBIDDEN, 403, "peer-$marker"))
            handler.problemOf(UpstreamException(IllegalStateException("mapped5xx-$marker")))
            handler.problemOf(IllegalArgumentException("mapped4xx-$marker"))
            handler.problemOf(UnsupportedOperationException("refused-$marker"))
            handler.problemOf(AbortedException("closed-$marker"))
        }
        events.isNotEmpty().assert().isTrue()
        events.forEach { event ->
            event.formattedMessage.assert().doesNotContain(marker)
            var proxy = event.throwableProxy
            while (proxy != null) {
                proxy.message.orEmpty().assert().doesNotContain(marker)
                proxy = proxy.cause
            }
        }
        // Class names and stack frames remain preserved on redacted throwables.
        events.any { event ->
            event.throwableProxy?.message == StorageUnavailableException::class.java.name &&
                event.throwableProxy.stackTraceElementProxyArray.isNotEmpty()
        }.assert().isTrue()
    }

    @Test
    fun `unreadable event wrapping a Jackson failure over a sensitive value logs neither the value nor its message`() {
        val sensitive = "SENSITIVE-ACCOUNT-4111-1111"
        val jacksonFailure = assertThrows<tools.jackson.core.JacksonException> {
            me.ahoo.wow.spi.json.WowJson.mapper.readValue("""{"amount":"$sensitive"}""", AmountPayload::class.java)
        }
        val unreadable = me.ahoo.wow.kernel.UnreadableEventException(
            cartType.ref(TENANT, "c-1"),
            3,
            "shop.cart.AmountUpdated",
            1,
            jacksonFailure,
        )
        val events = captureFailureLogs {
            val problem = problems().problemOf(unreadable, CONTEXT)
            problem.status.assert().isEqualTo(500)
        }
        events.isNotEmpty().assert().isTrue()
        events.forEach { event ->
            event.formattedMessage.assert().doesNotContain(sensitive)
            var proxy = event.throwableProxy
            while (proxy != null) {
                proxy.message.orEmpty().assert().doesNotContain(sensitive)
                proxy = proxy.cause
            }
        }
        events.any { event ->
            event.throwableProxy?.message == me.ahoo.wow.kernel.UnreadableEventException::class.java.name &&
                event.throwableProxy.cause?.message == jacksonFailure.javaClass.name
        }.assert().isTrue()
    }

    data class AmountPayload(val amount: Int)

    private fun simpleProblem(code: String, status: Int, detail: String) =
        WowProblemException(code, status, RetryAdvice.NONE, null, detail)

    private fun relayedProblem(code: String, status: Int, detail: String) =
        WowProblemException(code, status, RetryAdvice.NONE, null, detail, null, null, emptyList(), true, emptyList())

    private fun captureFailureLogs(block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(FailureProblems::class.java) as Logger
        val previousLevel = logger.level
        logger.level = Level.DEBUG
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
            return appender.list.toList()
        } finally {
            logger.detachAppender(appender)
            logger.level = previousLevel
        }
    }

    private companion object {
        const val UPSTREAM = "$CONTEXT.catalog.unreachable"
        const val CLAIMED = "$CONTEXT.claimed"
        const val IDP_DOWN = "$CONTEXT.idp.down"
    }
}
