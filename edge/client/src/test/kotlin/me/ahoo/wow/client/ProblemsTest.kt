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

package me.ahoo.wow.client

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Violation
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import java.net.http.HttpHeaders
import java.time.Instant
import kotlin.time.Duration.Companion.seconds

/** The problems a peer answers with, and what a retry may do (decisions D254 ③, D366 ②). */
class ProblemsTest {
    private val none = HttpHeaders.of(emptyMap()) { _, _ -> true }

    private fun read(status: Int, body: String, retryAfter: String? = null): PeerProblem {
        val headers = HttpHeaders.of(retryAfter?.let { mapOf("Retry-After" to listOf(it)) }.orEmpty()) { _, _ -> true }
        return Problems.read(status, headers, body.toByteArray())
    }

    @Test
    fun `what a retry may do should be the problem's retry member, else the catalog's of its code`() {
        read(503, """{"code":"wow.command.unknown","retry":"same-request"}""", "2").apply {
            retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
            retryAfter.assert().isEqualTo(2.seconds)
        }
        // The member wins over the catalog; its wait is the catalog's without a Retry-After.
        read(503, """{"code":"wow.command.unknown","retry":"none"}""").retry.assert().isEqualTo(RetryAdvice.NONE)
        read(429, """{"code":"wow.query.busy","retry":"new-request"}""").retryAfter.assert().isEqualTo(1.seconds)
        read(429, """{"code":"wow.query.busy"}""").retry.assert().isEqualTo(RetryAdvice.NEW_REQUEST)
        read(403, """{"code":"wow.auth.forbidden"}""").apply {
            retry.assert().isEqualTo(RetryAdvice.NONE)
            retryAfter.assert().isNull()
        }
        // A 502 or 504 of Wow's own is its code's.
        read(504, """{"code":"wow.query.timeout"}""").apply {
            retry.assert().isEqualTo(RetryAdvice.NONE)
            fromGateway.assert().isFalse()
        }
    }

    @Test
    fun `an answer that says nothing of a command's outcome should not read as a decided failure (#10452)`() {
        // Shared rows with TypeScript `problem.test.ts`, by name: the answer's status and body, what a retry may do,
        // and whether the client itself sends the command again.
        data class Row(val name: String, val status: Int, val body: String, val retry: RetryAdvice, val again: Boolean)
        val ownStatus = """{"status":1,"message":"x"}"""
        val wow500 = """{"type":"about:blank","title":"Internal Server Error","status":500,"retry":"none"}"""
        listOf(
            Row("a proxy's 500 page", 500, "<html>Oops</html>", RetryAdvice.SAME_REQUEST, false),
            Row("a gateway's 502 page", 502, "<html>Bad Gateway</html>", RetryAdvice.SAME_REQUEST, false),
            Row("a gateway's 504 page", 504, "<html>Gateway Timeout</html>", RetryAdvice.SAME_REQUEST, false),
            Row("a CDN's 524 page", 524, "<html>A timeout occurred</html>", RetryAdvice.SAME_REQUEST, false),
            Row("a 502 whose body has its own status", 502, ownStatus, RetryAdvice.SAME_REQUEST, false),
            Row("a proxy's 503 page", 503, "Unavailable", RetryAdvice.SAME_REQUEST, true),
            Row("a proxy's 429 page", 429, "Slow down", RetryAdvice.SAME_REQUEST, true),
            Row("a proxy's 403 page", 403, "<html>Forbidden</html>", RetryAdvice.NONE, false),
            Row("a service's 500 without a code", 500, wow500, RetryAdvice.NONE, false),
            Row("a failed command", 500, """{"status":500,"code":"wow.command.failed"}""", RetryAdvice.NONE, false),
        ).forEach { row ->
            read(row.status, row.body).apply {
                status.assert().describedAs(row.name).isEqualTo(row.status)
                retry.assert().describedAs(row.name).isEqualTo(row.retry)
                retriesCommand.assert().describedAs(row.name).isEqualTo(row.again)
            }
        }
    }

    private data class GatewayRow(
        val name: String,
        val status: Int,
        val body: String,
        val code: String?,
        val retry: RetryAdvice,
        val again: Boolean,
    )

    private val gatewayRows = listOf(
        GatewayRow(
            "a gateway's 502 with a code of its own",
            502,
            """{"status":502,"code":"BAD_GATEWAY","message":"upstream reset"}""",
            null,
            RetryAdvice.SAME_REQUEST,
            false,
        ),
        GatewayRow(
            "the same without a status",
            502,
            """{"code":"BAD_GATEWAY"}""",
            null,
            RetryAdvice.SAME_REQUEST,
            false,
        ),
        GatewayRow(
            "a gateway's 503 with a code of its own",
            503,
            """{"status":503,"code":"NO_UPSTREAM"}""",
            null,
            RetryAdvice.SAME_REQUEST,
            true,
        ),
        GatewayRow(
            "a gateway's 429 with a code of its own",
            429,
            """{"code":"TOO_MANY"}""",
            null,
            RetryAdvice.SAME_REQUEST,
            true,
        ),
        GatewayRow(
            "a gateway's 403 with a code of its own",
            403,
            """{"status":403,"code":"BLOCKED"}""",
            "BLOCKED",
            RetryAdvice.NONE,
            false,
        ),
        GatewayRow(
            "a domain's 503",
            503,
            """{"status":503,"code":"shop.cart.busy","retry":"none"}""",
            "shop.cart.busy",
            RetryAdvice.NONE,
            false,
        ),
        GatewayRow(
            "a domain's 503 a retry may get past",
            503,
            """{"code":"shop.cart.busy","retry":"same-request"}""",
            "shop.cart.busy",
            RetryAdvice.SAME_REQUEST,
            true,
        ),
        GatewayRow(
            "a domain's 503 with an advice of a later release",
            503,
            """{"code":"shop.cart.busy","retry":"elsewhere"}""",
            "shop.cart.busy",
            RetryAdvice.NONE,
            false,
        ),
        GatewayRow(
            "a framework code without an advice",
            503,
            """{"code":"wow.node.closing"}""",
            "wow.node.closing",
            RetryAdvice.SAME_REQUEST,
            true,
        ),
        GatewayRow(
            "a code only the type names",
            503,
            """{"type":"urn:wow:error:wow.node.closing"}""",
            "wow.node.closing",
            RetryAdvice.SAME_REQUEST,
            true,
        ),
        GatewayRow(
            "a gateway's 502 whose type names nothing of Wow's",
            502,
            """{"type":"https://gateway.example/reset"}""",
            null,
            RetryAdvice.SAME_REQUEST,
            false,
        ),
        GatewayRow("an advice alone", 502, """{"retry":"none"}""", null, RetryAdvice.NONE, false),
        GatewayRow(
            "a domain's 503 only its type tells as Wow's",
            503,
            """{"type":"urn:wow:error:shop.cart.busy","status":503,"code":"shop.cart.busy"}""",
            "shop.cart.busy",
            RetryAdvice.NONE,
            false,
        ),
        GatewayRow(
            "a gateway's 502 whose result is null",
            502,
            """{"code":"SYSTEM_ERROR","message":"x","result":null}""",
            null,
            RetryAdvice.SAME_REQUEST,
            false,
        ),
        GatewayRow(
            "the same with a status",
            502,
            """{"status":502,"code":"SYSTEM_ERROR","message":"x","result":null}""",
            null,
            RetryAdvice.SAME_REQUEST,
            false,
        ),
        GatewayRow(
            "CoSec's own 503",
            503,
            """{"type":"https://cosec.ahoo.me/problems/unavailable","status":503,"code":"UNAVAILABLE"}""",
            null,
            RetryAdvice.SAME_REQUEST,
            true,
        ),
        GatewayRow(
            "CoSec's own 429",
            429,
            """{"type":"https://cosec.ahoo.me/problems/too-many-requests","status":429,"code":"TOO_MANY_REQUESTS"}""",
            null,
            RetryAdvice.SAME_REQUEST,
            true,
        ),
    )

    @Test
    fun `a code should be the service's only beside what every Wow problem carries (#10541)`() {
        // Shared rows with TypeScript `problem.test.ts`, by name: the answer's status and body, the code and the advice
        // both clients read, and whether the client itself sends the command again.
        gatewayRows.forEach { row ->
            read(row.status, row.body).apply {
                code.assert().describedAs(row.name).isEqualTo(row.code)
                result.assert().describedAs(row.name).isNull()
                retry.assert().describedAs(row.name).isEqualTo(row.retry)
                retriesCommand.assert().describedAs(row.name).isEqualTo(row.again)
            }
        }
    }

    @Test
    fun `a problem should tell at any status whether a Wow service wrote its code (#10541)`() {
        // Shared rows with TypeScript `problem.test.ts` (`serviceCode`): the answer's body, and the service's code.
        val rows = mapOf(
            """{"code":"NOT_FOUND","message":"no route"}""" to null,
            """{"retry":"none"}""" to null,
            """{"code":"wow.query.x"}""" to "wow.query.x",
            """{"code":"a.b","retry":"none"}""" to "a.b",
            """{"type":"urn:wow:error:a.b"}""" to "a.b",
            // A peer's status a service passed on, and a code of a context named http.
            """{"code":"http.404","retry":"none"}""" to null,
            """{"code":"http.down","retry":"none"}""" to "http.down",
        )
        listOf(404, 405, 502).forEach { status ->
            rows.forEach { (body, serviceCode) ->
                read(status, body).serviceCode.assert().describedAs("%s %s", status, body).isEqualTo(serviceCode)
            }
        }
    }

    @Test
    fun `an answer should tell what came of an earlier attempt as the one table of both clients says (#10749)`() {
        val table = ClientJson.mapper.readTree(javaClass.getResource("/settled-commands.json")!!.readText())
        val rows = table["answers"].values()
        rows.map { it["earlier"].asString() }.toSet().assert().containsExactly("settled", "failed-after", "unknown")
        rows.forEach { row ->
            val body = row["body"].deepCopy() as ObjectNode
            body["result"]?.let { differs ->
                body.set("result", (table["result"].deepCopy() as ObjectNode).setAll(differs as ObjectNode))
            }
            // What failed after the command tells that it was carried out, or still may be: the request ends with it.
            val problem = read(row["status"].asInt(), body.toString())
            problem.tellsOutcome.assert().describedAs(row["what"].asString())
                .isEqualTo(row["earlier"].asString() != "unknown")
            problem.mayHaveCommitted.assert().describedAs(row["what"].asString())
                .isEqualTo(row["mayHaveCommitted"].asBoolean())
        }
    }

    @Test
    fun `an exception should name the status, not a gateway's own code, which stays in its words (#10541)`() {
        // The code is what a service that passes the exception on answers as its own.
        val said = mapOf(
            """{"code":"Request.Invalid","detail":"No route."}""" to "http.400",
            """{"code":"http.400","retry":"none"}""" to "http.400",
            """{"code":"shop.full","retry":"none"}""" to "shop.full",
        )
        said.forEach { (body, code) ->
            (read(400, body).exception("The command") as WowProblemException).code.assert()
                .describedAs(body).isEqualTo(code)
        }
        read(400, said.keys.first()).exception("The command").message.assert()
            .isEqualTo("The command was answered HTTP 400 Request.Invalid: No route.")
    }

    @Test
    fun `a gateway's own code should be the detail of a body without one (#10541)`() {
        // Shared with TypeScript `problem.test.ts`: it decides nothing, and names the cause.
        read(503, """{"status":503,"code":"NO_UPSTREAM"}""").apply {
            code.assert().isNull()
            detail.assert().isEqualTo("NO_UPSTREAM")
            exception("The command").message.assert().isEqualTo("The command was answered HTTP 503: NO_UPSTREAM")
        }
        read(502, """{"code":"BAD_GATEWAY","detail":"reset"}""").detail.assert().isEqualTo("reset")
        // One that is read as the code is not said twice.
        read(403, """{"code":"BLOCKED"}""").apply {
            code.assert().isEqualTo("BLOCKED")
            detail.assert().isNull()
        }
    }

    @Test
    fun `a code the caller has no entry of should take what a retry may do from the problem alone`() {
        // A domain's code, or one whose entry a peer's Manifest was read without (#7260): no Manifest is asked.
        read(503, """{"code":"shop.cart.busy","retry":"same-request"}""", "3").apply {
            retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
            retryAfter.assert().isEqualTo(3.seconds)
        }
        read(503, """{"code":"shop.cart.busy","retry":"none"}""", "3").apply {
            retry.assert().isEqualTo(RetryAdvice.NONE)
            retryAfter.assert().isNull()
        }
        // An advice the caller does not know is no advice to send again: its own decision, not a reading of a Manifest.
        read(503, """{"code":"shop.cart.busy","retry":"elsewhere"}""", "3").retry.assert().isEqualTo(RetryAdvice.NONE)
    }

    @Test
    fun `a framework code a later release added should be read by the problem's retry member`() {
        // The set of framework codes is open (#8484): a code this client's catalog lacks is acted on as it says.
        read(504, """{"code":"wow.command.later","retry":"same-request"}""").apply {
            code.assert().isEqualTo("wow.command.later")
            retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
            // Never sent again by the client at a 504: the caller decides.
            retriesCommand.assert().isFalse()
        }
        read(503, """{"code":"wow.node.later","retry":"new-request"}""").retry.assert()
            .isEqualTo(RetryAdvice.NEW_REQUEST)
        read(500, """{"code":"wow.command.later","retry":"none"}""").retry.assert().isEqualTo(RetryAdvice.NONE)
    }

    @Test
    fun `a command is retried with its request id and never at 504, a query whenever a retry may get past it`() {
        fun problem(status: Int, code: String, retry: RetryAdvice) = PeerProblem(status, code, null, null, retry, null)
        problem(503, FrameworkCodes.STORAGE_UNAVAILABLE, RetryAdvice.SAME_REQUEST).retriesCommand.assert().isTrue()
        // A wait that timed out may be sent again with the same request id, by the caller: the client does not.
        problem(504, FrameworkCodes.WAIT_TIMEOUT, RetryAdvice.SAME_REQUEST).retriesCommand.assert().isFalse()
        // A gateway's bare 5xx is the caller's to send again: neither a command nor a query is sent again here.
        listOf(500, 502, 504, 524).forEach { status ->
            PeerProblem(status, null, null, null, RetryAdvice.SAME_REQUEST, null).apply {
                retriesCommand.assert().isFalse()
                retriesQuery.assert().isFalse()
            }
        }
        // Wow's own 502 of a command keeps its retry.
        problem(502, FrameworkCodes.COMMAND_FAILED, RetryAdvice.SAME_REQUEST).retriesCommand.assert().isTrue()
        problem(429, FrameworkCodes.QUERY_BUSY, RetryAdvice.NEW_REQUEST).retriesCommand.assert().isFalse()
        problem(429, FrameworkCodes.QUERY_BUSY, RetryAdvice.NEW_REQUEST).retriesQuery.assert().isTrue()
        problem(503, FrameworkCodes.STORAGE_UNAVAILABLE, RetryAdvice.SAME_REQUEST).retriesQuery.assert().isTrue()
        problem(400, FrameworkCodes.QUERY_INVALID, RetryAdvice.NONE).retriesQuery.assert().isFalse()
        // A state read below its minimum version is the caller's to wait for.
        problem(
            409,
            FrameworkCodes.QUERY_MIN_VERSION_NOT_REACHED,
            RetryAdvice.NEW_REQUEST
        ).retriesQuery.assert().isFalse()
    }

    @Test
    fun `a 401's challenges should be read, every line, and carried by its exception (#10061)`() {
        val lines = listOf("Bearer realm=\"wow\"", "Basic realm=\"wow\"")
        val headers = HttpHeaders.of(mapOf("WWW-Authenticate" to lines)) { _, _ -> true }
        Problems.read(401, headers, """{"status":401,"code":"wow.auth.unauthenticated"}""".toByteArray()).apply {
            challenges.assert().isEqualTo(lines)
            (exception("The query") as WowProblemException).challenges.assert().isEqualTo(lines)
        }
        // None where the answer had none, and none on a problem raised here.
        read(401, """{"status":401}""").challenges.assert().isEmpty()
        WowProblemException(
            "wow.auth.unauthenticated",
            401,
            RetryAdvice.NONE,
            null,
            "No."
        ).challenges.assert().isEmpty()
    }

    @Test
    fun `a failure of the transport should be the problem of its catalog code`() {
        val failure = java.io.IOException("refused")
        PeerProblem.of(FrameworkCodes.PEER_UNAVAILABLE, "No node.", failure).apply {
            status.assert().isEqualTo(503)
            retry.assert().isEqualTo(RetryAdvice.NEW_REQUEST)
            retryAfter.assert().isEqualTo(1.seconds)
            val exception = exception("The query")
            exception.cause.assert().isSameAs(failure)
            // No peer answered it, so its message names no HTTP status to look for in a peer's log.
            exception.message.assert().isEqualTo("The query ended as wow.peer.unavailable: No node.")
        }
    }

    @Test
    fun `Retry-After should be seconds or an HTTP date, the time left until it`() {
        val now = Instant.parse("2026-10-20T10:00:00Z")
        // Shared table with TypeScript `problem.test.ts` (`parseRetryAfter`, #9237):
        // delay-seconds is `1*DIGIT` (no sign) and HTTP dates are RFC 1123 case-insensitively.
        val cases = listOf(
            "0" to 0.seconds,
            " 3 " to 3.seconds,
            "5" to 5.seconds,
            "+5" to null,
            "-1" to null,
            "-5" to null,
            "05" to 5.seconds,
            " 7 " to 7.seconds,
            "5.5" to null,
            "1e3" to null,
            "2147483648" to 2_147_483_648L.seconds,
            "9007199254740" to 9_007_199_254_740L.seconds,
            "9007199254741" to null,
            "4611686018427388" to null,
            "1797120000000000000" to null,
            Long.MAX_VALUE.toString() to null,
            "99999999999999999999" to null,
            "9".repeat(400) to null,
            "Tue, 20 Oct 2026 10:00:05 GMT" to 5.seconds,
            "TUE, 20 OCT 2026 10:00:05 GMT" to 5.seconds,
            "tue, 20 oct 2026 10:00:05 gmt" to 5.seconds,
            "Tue, 20 Oct 2026 10:00:05 +0000" to 5.seconds,
            "Tue, 20 Oct 2026 09:00:05 -0100" to 5.seconds,
            "Tue, 20 Oct 2026 10:00:05 +00:00" to null,
            "Tue, 20 Oct 2026 10:00 GMT" to 0.seconds,
            "Tue, 20 Oct 2026 10:00:05 UTC" to null,
            "20 Oct 2026 10:00:05 GMT" to 5.seconds,
            "20 oct 2026 10:00:05 gmt" to 5.seconds,
            "Tue, 20 Oct 202610:00:05 GMT" to null,
            "Tue, 20 Oct 2026 09:00:00 GMT" to 0.seconds,
            "Mon, 20 Oct 2026 10:00:05 GMT" to null,
            "Tue, 20 Oct 2026 10:00:05 -1900" to null,
            "Tue, 20 Oct 2026 10:00:05 +1801" to null,
            "Tue, 20 Oct 2026 10:00:05 +0160" to null,
            "Tue, 20 Oct 2026 10:00:60 GMT" to null,
            "Tue, 20 Oct 2026 10:60:00 GMT" to null,
            "Tue, 20 Oct 2026 24:00:00 GMT" to null,
            "31 Apr 2026 10:00:05 GMT" to null,
            "29 Feb 2026 10:00:05 GMT" to null,
            "00 Oct 2026 10:00:05 GMT" to null,
            "soon" to null,
        )
        cases.forEach { (value, expected) ->
            Problems.retryAfterOf(value, now).assert()
                .describedAs("retryAfterOf($value)")
                .isEqualTo(expected)
        }
    }

    @Test
    fun `Retry-After should reject non-four-digit offsets and non-strict RFC 1123 spellings (#9398)`() {
        val now = Instant.parse("2026-10-20T10:00:00Z")
        // Shared with TypeScript `problem.test.ts` (`parseRetryAfter`, #9398):
        // numeric offsets must be four digits (±HHMM, no seconds); time fields 2 digits; year 4 digits.
        val cases = listOf(
            "Tue, 20 Oct 2026 10:00:05 -0000" to 5.seconds,
            "Tue, 20 Oct 2026 15:00:05 +0100" to 14_405.seconds,
            "Tue, 20 Oct 2026 15:00:05 +010001" to null,
            "Tue, 20 Oct 2026 15:00:05 -010001" to null,
            "Tue, 20 Oct 2026 15:00:05 +01" to null,
            "Tue, 20 Oct 2026 10:00:05 Z" to null,
            "Tue, 20 Oct 2026 10:00:05 GMT " to 5.seconds,
            "Tue, 20 Oct 2026\t10:00:05 GMT" to null,
            "Tue, 20 Oct 2026 5:00:05 GMT" to null,
            "Tue, 20 Oct 2026 10:5:05 GMT" to null,
            "Tue, 20 Oct 2026 10:00:5 GMT" to null,
            "20 Oct 20260 10:00:05 GMT" to null,
            "06 Nov +12345 08:49:37 GMT" to null,
            "06 Nov +300000000 08:49:37 GMT" to null,
            "Tue, 20 Oct 94 10:00:05 GMT" to null,
            "Sunday, 06-Nov-94 08:49:37 GMT" to null,
            "Sun Nov  6 08:49:37 1994" to null,
            "Fri, 31 Dec 9999 23:59:59 GMT" to 251_609_810_399L.seconds,
            "9_007_199_254_740" to null,
            "123a" to null,
            "" to null,
        )
        cases.forEach { (value, expected) ->
            Problems.retryAfterOf(value, now).assert()
                .describedAs("retryAfterOf($value)")
                .isEqualTo(expected)
        }
    }

    @Test
    fun `Retry-After should handle leap days, offsets, and fall back to catalog wait on overflowing delay-seconds (#9348, #9349)`() {
        Problems.retryAfterOf("Tue, 29 Feb 2028 10:00:05 GMT", Instant.parse("2028-02-29T10:00:00Z"))
            .assert().isEqualTo(5.seconds)
        Problems.retryAfterOf("Tue, 20 Oct 2026 00:30:05 +0100", Instant.parse("2026-10-19T23:30:00Z"))
            .assert().isEqualTo(5.seconds)
        // Overflowing 16-to-19-digit delay-seconds fall back to the error catalog wait instead of Duration.INFINITE.
        val busy = """{"type":"urn:wow:error:wow.query.busy","title":"Busy","status":429,"code":"wow.query.busy"}"""
        val overflowing = listOf(
            "9007199254741",
            "4611686018427388",
            "1797120000000000000",
            Long.MAX_VALUE.toString(),
        )
        overflowing.forEach { header ->
            read(429, busy, header).retryAfter.assert()
                .describedAs("fallback for Retry-After: $header")
                .isEqualTo(1.seconds)
        }
    }

    @Test
    fun `a body that is no problem should keep its text as the detail`() {
        val proxy = Problems.read(502, none, "Bad gateway".toByteArray())
        proxy.code.assert().isNull()
        proxy.detail.assert().isEqualTo("Bad gateway")
        Problems.read(500, none, ByteArray(0)).detail.assert().isNull()
        Problems.read(500, none, "{\"code\":1,\"result\":{\"bad\":true}}".toByteArray()).let {
            it.code.assert().isNull()
            it.result.assert().isNull()
        }
        Problems.read(500, none, "[1]".toByteArray()).detail.assert().isEqualTo("[1]")
    }

    @Test
    fun `a problem should keep its title, violations and other members, and no detail it does not have`() {
        val body = """{"type":"urn:wow:error:wow.command.invalid","title":"Invalid command","status":400,""" +
            """"code":"wow.command.invalid","violations":[{"path":"amount","code":"positive"},{"path":1}],""" +
            """"limit":{"max":5}}"""
        Problems.read(400, none, body.toByteArray()).apply {
            title.assert().isEqualTo("Invalid command")
            detail.assert().isNull()
            violations.assert().containsExactly(Violation.of("amount", "positive", ""), Violation.of("", "", ""))
            extensions.assert().isEqualTo(mapOf("limit" to mapOf("max" to 5)))
        }
        Problems.read(400, none, """{"violations":{}}""".toByteArray()).violations.assert().isEmpty()
    }

    @Test
    fun `the exception of a problem should carry its violations, so the caller reads which fields the peer refused`() {
        val body = """{"type":"urn:wow:error:wow.request.invalid","title":"Invalid request","status":400,""" +
            """"code":"wow.request.invalid","violations":[{"path":"name","code":"not-blank","message":"blank"}]}"""
        val failure = Problems.read(400, none, body.toByteArray()).exception("The catalog's items")
        (failure as WowProblemException).code.assert().isEqualTo(FrameworkCodes.REQUEST_INVALID)
        failure.violations.assert().containsExactly(Violation.of("name", "not-blank", "blank"))
        failure.relayed.assert().isTrue()
    }

    @Test
    fun `a downstream problem exception is marked relayed while a local one is not`() {
        val unauthorized = Problems.read(
            401,
            none,
            """{"code":"wow.auth.unauthenticated","detail":"No token."}""".toByteArray(),
        ).exception("The peer call") as WowProblemException
        unauthorized.relayed.assert().isTrue()
        val forbidden = Problems.read(
            403,
            none,
            """{"code":"wow.call.command-forbidden","detail":"Not allowed."}""".toByteArray(),
        ).exception("The peer call") as WowProblemException
        forbidden.relayed.assert().isTrue()
        val streamed = Problems.ofMembers(
            """{"status":403,"code":"wow.auth.forbidden","detail":"Denied."}""",
        ).exception("The peer stream") as WowProblemException
        streamed.relayed.assert().isTrue()
        val local = WowProblemException(
            FrameworkCodes.AUTH_UNAUTHENTICATED,
            401,
            RetryAdvice.NONE,
            null,
            "Invalid credentials.",
        )
        local.relayed.assert().isFalse()
    }

    @Test
    fun `raw problem detail truncation should not split a UTF-16 surrogate pair (#9313)`() {
        val raw = "d".repeat(511) + "\uD83D\uDE00tail"
        val detail = Problems.read(502, none, raw.toByteArray()).detail!!
        detail.assert().isEqualTo("d".repeat(511))
        runCatching { detail.encodeToByteArray(throwOnInvalidSequence = true) }.isSuccess.assert().isTrue()
    }

    @Test
    fun `unreadable nested result marks resultUnreadable and is preserved by suppressing`() {
        val unreadable = read(
            422,
            """{"code":"shop.full","retry":"none","result":{"format":2,"status":"rejected"}}""",
        )
        unreadable.result.assert().isNull()
        unreadable.resultUnreadable.assert().isTrue()
        unreadable.mayHaveCommitted.assert().isTrue()
        unreadable.tellsOutcome.assert().isFalse()

        val suppressed = unreadable.suppressing(IllegalStateException("later failure"))
        suppressed.resultUnreadable.assert().isTrue()
        suppressed.mayHaveCommitted.assert().isTrue()
        suppressed.tellsOutcome.assert().isFalse()

        val voided = read(
            409,
            """{"code":"wow.command.request-voided","retry":"none","result":{"format":2,"status":"rejected"}}""",
        )
        voided.result.assert().isNull()
        voided.resultUnreadable.assert().isTrue()
        voided.mayHaveCommitted.assert().isFalse()
        voided.tellsOutcome.assert().isTrue()

        listOf("null", "\"x\"", "[]", "42").forEach { rawResult ->
            val nonObject = read(422, """{"code":"shop.full","retry":"none","result":$rawResult}""")
            nonObject.result.assert().describedAs(rawResult).isNull()
            nonObject.resultUnreadable.assert().describedAs(rawResult).isFalse()
            nonObject.mayHaveCommitted.assert().describedAs(rawResult).isFalse()
        }

        val spoofed = read(422, """{"code":"shop.full","retry":"none","resultUnreadable":true}""")
        spoofed.resultUnreadable.assert().isFalse()
        spoofed.mayHaveCommitted.assert().isFalse()
    }
}
