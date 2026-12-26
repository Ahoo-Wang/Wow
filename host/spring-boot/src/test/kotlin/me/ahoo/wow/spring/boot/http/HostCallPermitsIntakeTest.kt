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

package me.ahoo.wow.spring.boot.http

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.lifecycle.TransferOwner
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.command.CommandMessages
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import me.ahoo.wow.spring.boot.BANK
import me.ahoo.wow.spring.boot.Deposit
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.OpenAccount
import me.ahoo.wow.spring.boot.startHost
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * The host wires `wow.callers` into both the internal port and the node's command intake (#7741): a peer service
 * sending a command as itself through a context's command topic is held to its `wow.callers.<service>.commands`,
 * including domain allowlists, system commands, and misnamed entries (#7515), while the serving service's own identity
 * is exempt.
 */
class HostCallPermitsIntakeTest {
    class RecordedSignals : SignalSender {
        val signals = CopyOnWriteArrayList<WaitSignal>()
        override suspend fun send(origin: Origin, signal: WaitSignal, deadline: Long) {
            signals += signal
        }
    }

    @Configuration(proxyBeanMethods = false)
    class SignalCapture {
        @Bean
        fun recordedSignals(): RecordedSignals = RecordedSignals()
    }

    @Test
    fun `wow callers should reach the node's command intake and refuse disallowed service calls`(): Unit = runBlocking {
        startHost(
            "wow.callers.sales-service.commands[0]" to "bank.account.OpenAccount",
            "wow.callers.basketservice.commands[0]" to "bank.account.OpenAccount",
            sources = listOf(HostTestApp::class.java, SignalCapture::class.java),
        ).use { host ->
            val topics = host.context.getBean(InMemoryTopics::class.java)
            val names = host.context.getBean(SourceTopics::class.java)
            val recorded = host.context.getBean(RecordedSignals::class.java)
            val origin = Origin("desk-service", "desk-1")
            val hops = listOf(Hop.committed(BANK))

            suspend fun send(type: String, id: String, body: Any, caller: Caller) {
                val ref = AggregateType(BANK, "account").ref(caller.tenantId, id)
                val command = Command(id, id, ref, body, scope = Scope(id), caller = caller)
                val wire = ClusterCodec.wire(type, command, relayed = false)
                val wait = WaitContext("w-$id", origin, hops, System.currentTimeMillis() + 30_000)
                val partition = Partitioner.partitionOf(ref, topics.partitions(names.commandsOf(BANK)).size)
                topics.send(names.commandsOf(BANK), CommandMessages.command(wire, partition, wait))
            }

            val sales = Caller.ofService("sales-service", "acme")
            val misnamed = Caller.ofService("basket-service", "acme")
            val own = Caller.ofService(host.node.service, "acme")
            // Allowed by sales-service's allowlist.
            send("bank.account.OpenAccount", "a-1", OpenAccount("kim"), sales)
            // Refused: Deposit is not in sales-service's allowlist.
            send("bank.account.Deposit", "a-1-dep", Deposit(10), sales)
            // Refused: system command not listed for sales-service.
            send(Lifecycle.TRANSFER_OWNER, "a-1-trf", TransferOwner("bob"), sales)
            // Refused: basket-service matches misnamed wow.callers.basketservice (#7515).
            send("bank.account.OpenAccount", "a-misnamed", OpenAccount("bob"), misnamed)
            // Allowed: serving service's own identity is exempt.
            send("bank.account.OpenAccount", "a-own", OpenAccount("self"), own)

            withTimeout(10.seconds) {
                while (recorded.signals.count { it.result.status == CommandResult.Status.REJECTED } < 3 ||
                    "a-1" !in host.decided.ids ||
                    "a-own" !in host.decided.ids
                ) {
                    delay(5)
                }
            }
            val refusals = recorded.signals
                .map { it.result }
                .filter { it.status == CommandResult.Status.REJECTED }
                .associate { it.commandId to (it.error!!.code to it.error!!.message) }
            refusals["a-1-dep"]!!.first.assert().isEqualTo(FrameworkCodes.CALL_COMMAND_FORBIDDEN)
            refusals["a-1-dep"]!!.second.assert().contains("sales-service", "bank.account.Deposit")
            refusals["a-1-trf"]!!.first.assert().isEqualTo(FrameworkCodes.CALL_COMMAND_FORBIDDEN)
            refusals["a-1-trf"]!!.second.assert().contains("sales-service", Lifecycle.TRANSFER_OWNER)
            refusals["a-misnamed"]!!.first.assert().isEqualTo(FrameworkCodes.CALL_COMMAND_FORBIDDEN)
            refusals["a-misnamed"]!!.second.assert().contains("basket-service", "basketservice")
            host.decided.ids.assert().containsExactlyInAnyOrder("a-1", "a-own")
        }
    }
}
