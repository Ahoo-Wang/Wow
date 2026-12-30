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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.example.quickstart.BankServer
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.PeerContracts
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.net.URLClassLoader
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path

/**
 * Parity of [FakePeer]'s malformed-request refusals against a real server's internal port (#9426), plus positive and
 * edge cases for `Content-Type`, `If-Match`, `Wow-Scope`, `Wow-Wait`, `Wow-Wait-Timeout`, `Wow-Request-Id` and
 * `Wow-Call`. A request with two faults is refused for the one the port checks first (#10565).
 */
class FakePeerMalformedRequestsTest {
    private data class RequestCase(
        val name: String,
        val path: String = DEPOSIT,
        val headers: Map<String, String> = emptyMap(),
        val body: String? = """{"amount":10}""",
        val method: String = "POST",
        /** The base headers the request leaves out. */
        val without: Set<String> = emptySet(),
    )

    @Test
    fun `malformed requests should be refused alike by the fake and the real internal port without recording (#9426)`(
        @TempDir contracts: Path,
    ) {
        val baseHeaders = mapOf(WowHeaders.SERVICE to "shop-service", WowHeaders.CALL to callOf("acme"))
        val permit = mapOf("shop-service" to listOf("wow.lifecycle.DeleteAggregate"))
        val properties = mapOf("wow.callers.shop-service.commands[0]" to "wow.lifecycle.DeleteAggregate")

        wowServer<BankServer>("dev", properties = properties).use { realBank ->
            writeContract(contracts, realBank.bean<Manifest>())
            withContracts(contracts) {
                fakePeer("bank", permit).use { fakeBank ->
                    assertCasesMatch(realBank, fakeBank, baseHeaders)
                    assertUntypedRequestsMatch(realBank, fakeBank, baseHeaders)
                    fakeBank.calls.assert().isEmpty()
                    // A valid command still decodes cleanly through the SafeNumberJsonFactory reader (#11207).
                    WowHttp(fakeBank.url).use { fakeHttp ->
                        fakeHttp.post(DEPOSIT, """{"amount":10}""", baseHeaders).status.assert().isEqualTo(200)
                    }
                    fakeBank.calls.assert().hasSize(1)
                }
            }
        }
    }

    @Test
    fun `valid headers and media types should be accepted, and remaining If-Match edges refused (#9426)`(
        @TempDir contracts: Path,
    ) {
        val baseHeaders = mapOf(WowHeaders.SERVICE to "shop-service", WowHeaders.CALL to callOf("acme"))
        fakePeer("shipping").use { shipping ->
            WowHttp(shipping.url).use { http ->
                val ok = http.post(
                    "/shipping/parcel/parcel-10/ship-parcel",
                    """{"address":"10 Oak St"}""",
                    baseHeaders + mapOf(
                        "Content-Type" to "application/merge-patch+json",
                        WowHeaders.IF_MATCH to """"3", "3-0123456789abcdef",""",
                        WowHeaders.WAIT to "committed",
                        WowHeaders.WAIT_TIMEOUT to "5s",
                        WowHeaders.REQUEST_ID to " req-10 ",
                    ),
                )
                ok.status.assert().describedAs(ok.text).isEqualTo(200)
                shipping.called<ShipParcel>().requestId.assert().isEqualTo("req-10")

                val star = http.post(
                    "/shipping/parcel/parcel-11/ship-parcel",
                    """{"address":"11 Oak St"}""",
                    baseHeaders + mapOf(
                        WowHeaders.IF_MATCH to "*",
                        WowHeaders.WAIT to "committed",
                    ),
                )
                star.status.assert().describedAs(star.text).isEqualTo(200)
                shipping.called<ShipParcel>()

                val timeoutOnly = http.post(
                    "/shipping/parcel/parcel-13/ship-parcel",
                    """{"address":"13 Oak St"}""",
                    baseHeaders + mapOf(WowHeaders.WAIT_TIMEOUT to "5s"),
                )
                timeoutOnly.status.assert().describedAs(timeoutOnly.text).isEqualTo(200)
                shipping.called<ShipParcel>()

                for (badIfMatch in listOf(""""1" "2"""", ",", """"1"	"2"""")) {
                    val refused = http.post(
                        "/shipping/parcel/parcel-12/ship-parcel",
                        """{"address":"12 Oak St"}""",
                        baseHeaders + mapOf(WowHeaders.IF_MATCH to badIfMatch),
                    )
                    refused.status.assert().describedAs("$badIfMatch: ${refused.text}").isEqualTo(400)
                    refused.problem!!.code.assert().isEqualTo("wow.request.malformed")
                }
            }
            shipping.calls.assert().hasSize(3)
        }

        assertOperationalIfMatchRefused(contracts, baseHeaders)
    }

    private fun assertCasesMatch(realBank: WowServer, fakeBank: FakePeer, baseHeaders: Map<String, String>) {
        WowHttp(fakeBank.url).use { fakeHttp ->
            for (case in malformedCases() + twoFaultCases()) {
                val headers = baseHeaders - case.without + case.headers
                val real = realBank.internal.request(case.method, case.path, case.body, headers)
                val fake = fakeHttp.request(case.method, case.path, case.body, headers)
                readOf(fake).assert().describedAs(case.name).isEqualTo(readOf(real))
            }
        }
    }

    private fun assertUntypedRequestsMatch(
        realBank: WowServer,
        fakeBank: FakePeer,
        baseHeaders: Map<String, String>,
    ) {
        val untypedCases = listOf(
            RequestCase("POST without Content-Type", path = DEPOSIT, body = null, method = "POST"),
            RequestCase("DELETE with body and no Content-Type", path = DELETE, body = "{}", method = "DELETE"),
        )
        HttpClient.newHttpClient().use { raw ->
            for (case in untypedCases) {
                val real = rawSend(raw, realBank.internal.base, case, baseHeaders)
                val fake = rawSend(raw, fakeBank.url, case, baseHeaders)
                readOf(fake).assert().describedAs(case.name).isEqualTo(readOf(real))
                fake.status.assert().isEqualTo(415)
            }
        }
    }

    private fun assertOperationalIfMatchRefused(contracts: Path, baseHeaders: Map<String, String>) {
        writeBankJobsContract(contracts)
        val permit = mapOf("shop-service" to listOf(ScheduleJobs.ENABLE_JOB))
        withContracts(contracts) {
            fakePeer("bank", permit).use { bank ->
                WowHttp(bank.url).use { http ->
                    val refused = http.post(
                        ENABLE_JOB,
                        """{"job":"daily"}""",
                        baseHeaders + mapOf(WowHeaders.IF_MATCH to """"1""""),
                    )
                    refused.status.assert().describedAs(refused.text).isEqualTo(400)
                    refused.problem!!.code.assert().isEqualTo("wow.request.malformed")
                    refused.problem!!.detail.assert().contains("takes no If-Match")
                }
                bank.calls.assert().isEmpty()
            }
        }
    }

    private fun malformedCases(): List<RequestCase> = listOf(
        RequestCase("no Wow-Service", without = setOf(WowHeaders.SERVICE)),
        RequestCase("no Wow-Call", without = setOf(WowHeaders.CALL)),
        RequestCase("a malformed Wow-Call", headers = mapOf(WowHeaders.CALL to "not-a-call")),
        RequestCase("a blank Wow-Call", headers = mapOf(WowHeaders.CALL to "")),
        RequestCase("a query parameter on the command path", path = "$DEPOSIT?extra=1"),
        RequestCase("a malformed Wow-Wait", headers = mapOf(WowHeaders.WAIT to "garbage")),
        RequestCase("a malformed Wow-Wait-Timeout", headers = mapOf(WowHeaders.WAIT_TIMEOUT to "garbage")),
        RequestCase("a malformed Wow-Scope", headers = mapOf(WowHeaders.SCOPE to "garbage")),
        RequestCase("a valid Wow-Scope on a call", headers = mapOf(WowHeaders.SCOPE to "tenant=\"t1\"")),
        RequestCase("a malformed If-Match", headers = mapOf(WowHeaders.IF_MATCH to "garbage")),
        RequestCase("a weak If-Match", headers = mapOf(WowHeaders.IF_MATCH to """W/"3"""")),
        RequestCase("an If-Match with two versions", headers = mapOf(WowHeaders.IF_MATCH to """"1", "2"""")),
        RequestCase(
            "If-Match * on a creation command",
            path = OPEN_ACCOUNT,
            headers = mapOf(WowHeaders.IF_MATCH to "*"),
            body = """{"owner":"Alice"}""",
        ),
        RequestCase("a body sent as text/plain", headers = mapOf("Content-Type" to "text/plain")),
        RequestCase("a body sent as application/xml", headers = mapOf("Content-Type" to "application/xml")),
        RequestCase("a body sent as text/foo+json", headers = mapOf("Content-Type" to "text/foo+json")),
        RequestCase("a malformed Content-Type", headers = mapOf("Content-Type" to "not-a-media-type")),
        RequestCase("a blank Wow-Request-Id", headers = mapOf(WowHeaders.REQUEST_ID to "  ")),
        RequestCase("a bare overflowing float (#11207)", body = "1e2147483648"),
        RequestCase("an overflowing float field (#11207)", body = """{"amount":1e2147483648}"""),
    )

    /** Each fault with the next one the port checks for: the first of the two is the one answered. */
    private fun twoFaultCases(): List<RequestCase> = listOf(
        RequestCase(
            "a query parameter, and a command the service may not call",
            path = "$RESTORE?extra=1",
            body = "{}",
        ),
        RequestCase(
            "a command the service may not call, and a wrong Content-Type",
            path = RESTORE,
            headers = mapOf("Content-Type" to "text/plain"),
            body = "{}",
        ),
        RequestCase(
            "a wrong Content-Type, and a malformed If-Match",
            headers = mapOf("Content-Type" to "text/plain", WowHeaders.IF_MATCH to "garbage"),
        ),
        RequestCase(
            "a malformed If-Match, and a malformed Wow-Scope",
            headers = mapOf(WowHeaders.IF_MATCH to "garbage", WowHeaders.SCOPE to "garbage"),
        ),
        RequestCase(
            "a malformed Wow-Scope, and a malformed Wow-Wait",
            headers = mapOf(WowHeaders.SCOPE to "garbage", WowHeaders.WAIT to "garbage"),
        ),
        RequestCase(
            "a malformed Wow-Wait, and a blank Wow-Request-Id",
            headers = mapOf(WowHeaders.WAIT to "garbage", WowHeaders.REQUEST_ID to "  "),
        ),
        RequestCase(
            "a blank Wow-Request-Id, and a valid Wow-Scope on a call",
            headers = mapOf(WowHeaders.REQUEST_ID to "  ", WowHeaders.SCOPE to "tenant=\"t1\""),
        ),
    )

    private fun rawSend(
        client: HttpClient,
        base: URI,
        case: RequestCase,
        headers: Map<String, String>,
    ): Answer {
        val publisher = case.body?.let { HttpRequest.BodyPublishers.ofString(it) }
            ?: HttpRequest.BodyPublishers.noBody()
        val request = HttpRequest.newBuilder(base.resolve(case.path)).method(case.method, publisher).apply {
            headers.forEach(::header)
        }.build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        return Answer(response.statusCode(), response.headers().map(), response.body())
    }

    private fun readOf(answer: Answer): String = when {
        answer.problem != null -> answer.problem!!.let { problem ->
            val violations = problem.violations.map { "${it.path} ${it.code} ${it.message}" }
            "${answer.status} ${problem.code} ${problem.title} :: ${problem.detail} $violations"
        }
        answer.status < 400 -> "${answer.status} ok"
        else -> "${answer.status} (${answer.text.take(120)})"
    }

    private fun writeContract(contracts: Path, manifest: Manifest) {
        val resource = contracts.resolve(PeerContracts.RESOURCE)
        Files.createDirectories(resource.parent)
        Files.write(resource, WowJson.mapper.writeValueAsBytes(ManifestTree.write(manifest)))
    }

    @Suppress("UNCHECKED_CAST")
    private fun writeBankJobsContract(contracts: Path) {
        val manifest = wowServer<BankServer>("dev").use { it.bean<Manifest>() }
        val written = ManifestTree.write(
            Manifest(contexts = listOf(ContextManifest(name = "bank", commands = SystemCommands.jobs("bank")))),
        )
        val jobs = (written["contexts"] as List<*>).single().let { it as Map<*, *> }["commands"]
        val tree = ManifestTree.write(manifest).toMutableMap()
        tree["contexts"] = (tree["contexts"] as List<*>).map { context ->
            val map = context as Map<String, Any?>
            if (map["name"] != "bank") context else map + ("commands" to jobs)
        }
        val resource = contracts.resolve(PeerContracts.RESOURCE)
        Files.createDirectories(resource.parent)
        Files.write(resource, WowJson.mapper.writeValueAsBytes(tree))
    }

    private fun <T> withContracts(directory: Path, block: () -> T): T {
        val thread = Thread.currentThread()
        val previous = thread.contextClassLoader
        return URLClassLoader(arrayOf(directory.toUri().toURL()), previous).use { loader ->
            thread.contextClassLoader = loader
            try {
                block()
            } finally {
                thread.contextClassLoader = previous
            }
        }
    }

    private fun callOf(tenantId: String): String = CallHeaders.format(
        CallContext("command-1", tenantId, Scope.NONE, Causation("command-1", "command-1")),
    )

    private companion object {
        const val DEPOSIT = "/bank/account/acc-1/deposit"
        const val OPEN_ACCOUNT = "/bank/account/acc-1/open-account"
        const val DELETE = "/bank/account/acc-1"
        const val RESTORE = "/bank/account/acc-1/wow.lifecycle.restore-aggregate"
        const val ENABLE_JOB = "/bank/schedule/daily/wow.schedule.enable-job"
    }
}
