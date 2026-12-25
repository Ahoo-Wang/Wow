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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.spi.json.WowEnums
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import java.net.http.HttpHeaders

/**
 * Shared cross-language command and problem answer fixture (`/command-answers.json`): verifies Kotlin `:client`
 * matches TypeScript `@ahoo-wang/wow-client` (`commandAnswersFixture.test.ts`) on every problem answer, 2xx command
 * answer, and SSE command stream.
 */
class CommandAnswersFixtureTest {
    data class AddItem(val sku: String)

    private val peer = FakePeer()
    private val cart = AggregateType("shop", "cart")
    private val ref = cart.ref("t1", "cart-1")
    private val none = HttpHeaders.of(emptyMap()) { _, _ -> true }

    private val user = WowClient.openUser(
        UserCredential.NONE,
        EndpointResolver.of(mapOf("shop" to peer.base), mapOf("shop" to peer.base)),
        WowClientOptions(retry = RetryPolicy.NONE),
        contracts = contractOf(cart, AddItem::class.java),
    ).commands

    private val table: JsonNode = ClientJson.mapper.readTree(
        javaClass.getResource("/command-answers.json")!!.readText(),
    )

    @AfterEach
    fun close() {
        peer.close()
    }

    private fun request() = CommandRequest.builder(ref, AddItem("sku-1")).requestId("r-1").build()

    @Test
    fun `problem answers should match the shared cross-language table`(): Unit = runBlocking {
        val rows = table["problems"].values()
        rows.assert().isNotEmpty()
        rows.forEach { row ->
            val what = row["what"].asString()
            val status = row["status"].asInt()
            val bodyJson = row["body"].toString()
            val expectedHasResult = row["hasResult"].asBoolean()
            val expectedCode = row["code"].takeUnless { it.isNull }?.asString()
            val expectedRetry = WireNames.entryOf<RetryAdvice>(row["retry"].asString())!!
            val expectedOutcome = row["outcome"].asString()
            val expectedMayHaveCommitted = row["mayHaveCommitted"].asBoolean()

            val problem = Problems.read(status, none, bodyJson.toByteArray())
            (problem.result != null).assert().describedAs("$what: hasResult").isEqualTo(expectedHasResult)
            problem.code.assert().describedAs("$what: code").isEqualTo(expectedCode)
            problem.retry.assert().describedAs("$what: retry").isEqualTo(expectedRetry)
            problem.mayHaveCommitted.assert().describedAs("$what: mayHaveCommitted")
                .isEqualTo(expectedMayHaveCommitted)

            peer.reply(Reply(status, mapOf("Content-Type" to "application/problem+json"), bodyJson.toByteArray()))
            val thrown = runCatching { user.wait(request()) }.exceptionOrNull()
            when (expectedOutcome) {
                "rejected" -> thrown.assert().describedAs("$what: outcome")
                    .isInstanceOf(CommandRejectedException::class.java)
                "problem" -> thrown.assert().describedAs("$what: outcome")
                    .isInstanceOf(WowProblemException::class.java)
                else -> error("Unknown expected outcome: $expectedOutcome")
            }
        }
    }

    @Test
    fun `2xx command responses should match the shared cross-language table`(): Unit = runBlocking {
        val rows = table["responses"].values()
        rows.assert().isNotEmpty()
        rows.forEach { row ->
            val what = row["what"].asString()
            val bodyJson = row["body"].toString()
            val expectedOutcome = row["outcome"].asString()

            peer.reply(Reply(200, mapOf("Content-Type" to "application/json"), bodyJson.toByteArray()))
            val result = runCatching { user.wait(request()) }
            when (expectedOutcome) {
                "succeeded" -> result.getOrThrow().status.assert().describedAs(what)
                    .isEqualTo(CommandResult.Status.SUCCEEDED)
                "rejected" -> result.exceptionOrNull().assert().describedAs(what)
                    .isInstanceOf(CommandRejectedException::class.java)
                "unknown" -> {
                    val failure = result.exceptionOrNull()
                    failure.assert().describedAs(what).isInstanceOf(WowProblemException::class.java)
                    (failure as WowProblemException).code.assert().describedAs(what)
                        .isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
                    failure.retry.assert().describedAs(what).isEqualTo(RetryAdvice.SAME_REQUEST)
                }
                else -> error("Unknown expected outcome: $expectedOutcome")
            }
        }
    }

    @Test
    fun `SSE command streams should match the shared cross-language table`(): Unit = runBlocking {
        val rows = table["streams"].values()
        rows.assert().isNotEmpty()
        rows.forEach { row ->
            val what = row["what"].asString()
            val expectedStages = row["stages"].values().map { WowEnums.tolerantStage(it.asString()) }
            val expectedOutcome = row["outcome"].asString()
            val frames = row["events"].values().map { ev ->
                val eventLine = ev["event"]?.takeUnless { it.isNull }?.asString()?.let { "event: $it\n" }.orEmpty()
                val dataText = ev["rawData"]?.asString() ?: ev["data"].toString()
                "${eventLine}data: $dataText\n\n"
            }

            peer.reply(Reply.events(*frames.toTypedArray()))
            val emitted = mutableListOf<CommandResult>()
            val failure = runCatching { user.stream(request()).toList(emitted) }.exceptionOrNull()
            emitted.map { it.hop.stage }.assert().describedAs("$what: stages").isEqualTo(expectedStages)
            when (expectedOutcome) {
                "complete" -> failure.assert().describedAs("$what: outcome").isNull()
                "unknown" -> {
                    failure.assert().describedAs("$what: outcome").isInstanceOf(WowProblemException::class.java)
                    (failure as WowProblemException).code.assert().describedAs("$what: code")
                        .isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
                    failure.retry.assert().describedAs("$what: retry").isEqualTo(RetryAdvice.SAME_REQUEST)
                }
                else -> error("Unknown expected outcome: $expectedOutcome")
            }
        }
    }
}
