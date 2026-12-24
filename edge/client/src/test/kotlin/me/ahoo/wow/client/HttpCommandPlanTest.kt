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
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.wire.WireNames
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What the HTTP command client does with a wait plan in service mode, where its peer answers at the commit (#10431). */
class HttpCommandPlanTest {
    data class DeliverItems(val items: List<String>)

    private val peer = FakePeer()

    @AfterEach
    fun close() {
        peer.close()
    }

    private val ref = BOX.ref("t1", "a b")
    private val alice = Caller.of(tenantId = "t1", scope = Scope("alice"), subject = "alice")
    private val client = WowClient.open(
        ClientMode.Service("basket-service"),
        EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)),
        WowClientOptions(retry = RetryPolicy.of(backoff = 1.milliseconds)),
        contracts = contractOf(BOX, DeliverItems::class.java),
    ).commands

    /** The answers of `wait` and of `stream` to [request] in service mode, the rejection `wait` throws as its result. */
    private suspend fun answersOf(request: CommandRequest<*>): Map<String, CommandResult> {
        val commands = client.of(alice)
        return mapOf(
            "wait" to try {
                commands.wait(request)
            } catch (rejected: CommandRejectedException) {
                rejected.requestId.assert().isEqualTo(rejected.result.requestId)
                rejected.result
            },
            "stream" to commands.stream(request).toList().single(),
        )
    }

    @Test
    fun `a service-mode command should be sent with no plan past the commit, and refused with one (#10431)`(): Unit =
        runBlocking {
            peer.reply(Reply.json(resultOf(ref)))
            val audited = Hop.handled("audit")
            val sent = mapOf(
                "no plan" to null,
                "the default" to WaitPlan.DEFAULT,
                "the default within a timeout" to WaitPlan.DEFAULT.within(3.seconds),
                "accepted" to WaitPlan.ACCEPTED,
                "committed" to WaitPlan.COMMITTED,
                "committed in the command's own context" to WaitPlan.of(Hop.committed("mail")),
            )
            val refused = mapOf(
                "snapshot" to WaitPlan.SNAPSHOT,
                "queryable" to WaitPlan.of(Hop.queryable()),
                "handled" to WaitPlan.of(audited),
                "committed > handled" to WaitPlan.of(Hop.committed(), audited),
                "committed in another context" to WaitPlan.of(Hop.committed("post")),
            )
            // Each row's outcome, so that a failure lists them all.
            val outcomes = (sent + refused).flatMap { (row, plan) ->
                listOf(ref, BOX.unassigned("t1")).flatMap { target ->
                    val request = CommandRequest.builder(target, DeliverItems(emptyList())).wait(plan).build()
                    peer.taken.clear()
                    val answers = answersOf(request).map { (call, result) ->
                        "$row, $call to ${target.id}" to (result.error?.code ?: WireNames.of(result.hop.stage))
                    }
                    answers + ("$row to ${target.id}, requests sent" to peer.taken.size)
                }
            }.toMap()
            fun expected(rows: Set<String>, answer: String, requests: Int) = rows.flatMap { row ->
                listOf(ref.id, BOX.unassigned("t1").id).flatMap { id ->
                    listOf(
                        "$row, wait to $id" to answer,
                        "$row, stream to $id" to answer,
                        "$row to $id, requests sent" to requests,
                    )
                }
            }
            outcomes.assert().isEqualTo(
                (expected(sent.keys, "committed", 2) + expected(refused.keys, FrameworkCodes.WAIT_INVALID, 0)).toMap(),
            )
        }

    @Test
    fun `a creation refused for its plan should name no aggregate, and say what to wait for (#10431)`(): Unit =
        runBlocking {
            val creation = CommandRequest.builder(DeliverItems(emptyList()))
                .wait(WaitPlan.of(Hop.committed(), Hop.snapshot()))
                .requestId("r-9")
                .build()
            answersOf(creation).forEach { (call, result) ->
                result.status.assert().describedAs(call).isEqualTo(CommandResult.Status.REJECTED)
                result.hop.assert().isEqualTo(Hop.accepted("mail"))
                result.ref.assert().isEqualTo(BOX.unassigned("t1"))
                result.requestId.assert().isEqualTo("r-9")
                result.error!!.message.assert().isEqualTo(
                    "A command of mail.box goes to the internal port of the service that serves it, which answers at " +
                        "its COMMITTED; hop snapshot is not followed. Wait for COMMITTED, then read " +
                        "state(id, minVersion) with the version of its result.",
                )
            }
            // The id is decided first, as its target decides it.
            val unsendable = CommandRequest.builder(BOX.ref("t1", ".."), DeliverItems(emptyList()))
                .wait(WaitPlan.SNAPSHOT).build()
            answersOf(unsendable).values.map { it.error!!.code }.distinct().assert()
                .containsExactly(FrameworkCodes.COMMAND_MALFORMED)
            peer.taken.assert().isEmpty()
        }
}
