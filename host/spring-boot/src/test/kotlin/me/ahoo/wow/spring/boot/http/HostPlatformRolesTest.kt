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
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.DevelopmentHeaders
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.command.CommandMessages
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spring.boot.BANK
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.OpenAccount
import me.ahoo.wow.spring.boot.startHost
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import kotlin.time.Duration.Companion.seconds

/**
 * The services' platform roles, united by the host into the edge's options and the node's command intake, and refused
 * outside the platform tenant at both (#7346, #7786).
 */
class HostPlatformRolesTest {
    /** Two services' declarations, as two beans. */
    @Configuration(proxyBeanMethods = false)
    class Declared {
        @Bean
        fun catalogRoles(): PlatformRoles = PlatformRoles.of("catalog.admin", "catalog.viewer")

        @Bean
        fun storeRoles(): PlatformRoles = PlatformRoles.of("store.system-writer")
    }

    /** An application's own options, which the host's do not replace. */
    @Configuration(proxyBeanMethods = false)
    class OwnOptions {
        @Bean
        fun httpOptions(): WowHttpOptions = WowHttpOptions(requestFacts = setOf("X-Trace"))
    }

    private fun caller(tenant: String, role: String) = mapOf(
        DevelopmentHeaders.USER to "mallory",
        DevelopmentHeaders.TENANT to tenant,
        DevelopmentHeaders.ROLES to role,
    )

    @Test
    fun `every PlatformRoles bean should reach the edge, and a caller of another tenant holding one be refused`() {
        startHost(sources = listOf(HostTestApp::class.java, Declared::class.java)).use { host ->
            host.context.getBean(WowHttpOptions::class.java).platformRoles.names.assert()
                .containsExactlyInAnyOrder("catalog.admin", "catalog.viewer", "store.system-writer")
            val refused = host.get("/wow/openapi", caller("acme", "store.system-writer"))
            refused.status.assert().isEqualTo(403)
            refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            refused.body!!["detail"].asString().assert().isEqualTo(
                "The caller of tenant acme holds store.system-writer, a platform role, which counts only for a " +
                    "caller of tenant (platform).",
            )
            host.get("/wow/openapi", caller(Caller.PLATFORM_TENANT, "catalog.admin")).status.assert().isEqualTo(200)
            // A role no service declared is a tenant's own.
            host.get("/wow/openapi", caller("acme", "store.shared-writer")).status.assert().isEqualTo(200)
        }
    }

    /**
     * The same beans reach the node's command intake, every one of them: a caller's request another service relayed (a
     * record its relaying node marked) from a caller of another tenant holding a role of either bean is refused there
     * with the edge's code and words; the platform tenant's caller holding one opens the account.
     *
     * Each record asks for a rejection receipt (`replyTo`), which no relaying node writes for a caller's request (the
     * caller's wait travels with the record instead): the receipt is only how this test reads the intake's refusal from
     * outside the node.
     */
    @Test
    fun `every PlatformRoles bean should reach the node's intake, which refuses a relayed caller of another tenant holding one`():
        Unit = runBlocking {
        startHost(sources = listOf(HostTestApp::class.java, Declared::class.java)).use { host ->
            val topics = host.context.getBean(InMemoryTopics::class.java)
            val names = host.context.getBean(SourceTopics::class.java)
            topics.create(names.receiptsOf("desk"), 1)
            suspend fun relay(id: String, caller: Caller) {
                val ref = AggregateType(BANK, "account").ref(caller.tenantId, id)
                val command = Command(id, id, ref, OpenAccount("kim"), scope = Scope(id), caller = caller)
                val reply = ReplyTo("desk", "DeskSaga.onOpened", AggregateType("desk", "desk").ref("acme", "d-1"), 1)
                val wire = ClusterCodec.wire("bank.account.OpenAccount", command, reply, relayed = true)
                val partition = Partitioner.partitionOf(ref, topics.partitions(names.commandsOf(BANK)).size)
                topics.send(names.commandsOf(BANK), CommandMessages.command(wire, partition))
            }
            // A role of the second bean, one only the first declares, and the platform tenant's caller.
            relay("a-1", Caller.of("acme", Scope("a-1"), "mallory", roles = listOf("store.system-writer")))
            relay("a-3", Caller.of("acme", Scope("a-3"), "mallory", roles = listOf("catalog.viewer")))
            relay("a-2", Caller.of(Caller.PLATFORM_TENANT, Scope("a-2"), "ops", roles = listOf("catalog.admin")))
            withTimeout(10.seconds) {
                while (topics.messages(names.receiptsOf("desk")).size < 2 || "a-2" !in host.decided.ids) {
                    delay(5)
                }
            }
            val refusals = topics.messages(names.receiptsOf("desk"))
                .map { CommandMessages.rejectedOf(EnvelopeCodec.decode(it.value)) }
                .associate { it.ref.id to (it.error.code to it.error.message) }
            fun refusal(role: String): Pair<String, String> {
                val message = "The caller of tenant acme holds $role, a platform role, which counts only for a caller " +
                    "of tenant (platform)."
                return FrameworkCodes.AUTH_FORBIDDEN to message
            }
            refusals.assert().isEqualTo(
                mapOf("a-1" to refusal("store.system-writer"), "a-3" to refusal("catalog.viewer")),
            )
            host.decided.ids.assert().containsExactly("a-2")
        }
    }

    @Test
    fun `the platform roles should join an application's own options`() {
        startHost(sources = listOf(HostTestApp::class.java, Declared::class.java, OwnOptions::class.java)).use { host ->
            val options = host.context.getBean(WowHttpOptions::class.java)
            options.requestFacts.assert().containsExactly("X-Trace")
            options.platformRoles.names.assert().contains("store.system-writer")
        }
    }
}
