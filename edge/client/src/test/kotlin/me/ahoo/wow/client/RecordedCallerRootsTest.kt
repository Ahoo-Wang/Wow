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
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.spi.wire.CallWires
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.milliseconds

/**
 * What a service-mode client asserts as its root for the recorded caller of a command no end user sent (#7642): no
 * operator, where the command's own operator, a framework component's, would have been taken by the peer for a
 * service's (`PeerRoots`). So a decide function of a timer-fired command that reads a peer, or sends it a command, as
 * its recorded caller does so as the anonymous caller of the command's tenant and scope.
 */
class RecordedCallerRootsTest {
    data class DeliverItems(val items: List<String>)

    private val peer = FakePeer()

    @AfterEach
    fun close() {
        peer.close()
    }

    /** A timer-fired command of alice's box in `t1`, its operator the timer's. */
    private val fired = Command(
        "c-1",
        "r-1",
        BOX.ref("t1", "x"),
        DeliverItems(emptyList()),
        scope = Scope("alice"),
        operator = Operator.system("timer", "t1"),
    )

    private val client = WowClient.openService(
        "basket-service",
        EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)),
        WowClientOptions(retry = RetryPolicy.of(backoff = 1.milliseconds)),
        contracts = contractOf(BOX, DeliverItems::class.java),
    )

    private fun rootOfLast() = CallWires.decode(peer.taken.last().headers.getValue(WowHeaders.CALL))

    @Test
    fun `a command sent as the recorded caller roots no operator, in the command's tenant and scope`(): Unit =
        runBlocking {
            peer.reply(Reply.json(resultOf(BOX.ref("t1", "x"))))
            client.commands.of(fired.recordedCaller)
                .wait(CommandRequest.builder(DeliverItems(emptyList())).aggregateId("x").build())
            val root = rootOfLast()
            root.operator.assert().isNull()
            root.tenantId.assert().isEqualTo("t1")
            Scope(root.ownerId, root.spaceId).assert().isEqualTo(Scope("alice"))
        }

    @Test
    fun `a read as the recorded caller roots no operator, in the command's tenant and scope`(): Unit = runBlocking {
        peer.reply(Reply.json(mapOf("list" to emptyList<Any>(), "limited" to false)))
        client.queries.of(fired.recordedCaller).snapshots(BOX).list(ListQuery(MatchAllFilter)).toList()
        val root = rootOfLast()
        root.operator.assert().isNull()
        root.tenantId.assert().isEqualTo("t1")
        Scope(root.ownerId, root.spaceId).assert().isEqualTo(Scope("alice"))
        root.request!!.tenantLevel.assert().isFalse()
    }

    /** #10304: a timer's command of no owner reaches the whole tenant, and its reads of a peer say so. */
    @Test
    fun `a read as the recorded caller of a derived command without an owner states its tenant level, and one of a command nothing derived does not`(): Unit =
        runBlocking {
            val unowned = fired.copyWith(scope = Scope.NONE)
            for (derived in listOf(true, false)) {
                val command = unowned.copyWith(causation = Causation("root-1", "root-1").takeIf { derived })
                peer.reply(Reply.json(mapOf("list" to emptyList<Any>(), "limited" to false)))
                client.queries.of(command.recordedCaller).snapshots(BOX).list(ListQuery(MatchAllFilter)).toList()
                val root = rootOfLast()
                root.operator.assert().isNull()
                root.ownerId.assert().isNull()
                root.request!!.tenantLevel.assert().describedAs("derived: $derived").isEqualTo(derived)
            }
        }
}
