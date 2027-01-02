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

package me.ahoo.wow.spring.boot

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.wire.DevelopmentHeaders
import me.ahoo.wow.http.ops.OpsPaths
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ListingKeys
import me.ahoo.wow.runtime.node.SubscriptionFactory
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spring.boot.HostQueryFixtures.eventually
import me.ahoo.wow.spring.boot.HostQueryFixtures.openAccount
import me.ahoo.wow.spring.boot.http.NodePublicPort.Companion.operationalCommands
import me.ahoo.wow.spring.boot.http.NodePublicPort.Companion.refusedWithoutAuthorizer
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A host without a command authorizer that decides Wow's operational commands: its operator's routes, and Wow's system
 * commands of the built-in aggregates, which its public port refuses (UI-50).
 */
class HostParkedOpsAuthorizationTest {
    @Test
    fun `without an authorizer the operator's routes are served, and every read and action refused`() {
        startHost("wow.http.ops.enabled" to true).use { bare ->
            bare.post("${OpsPaths.PARKED}/${OpsPaths.LIST}").status.assert().isEqualTo(403)
            // No CommandAuthorizer bean: the node's gateway has none, so the public port refuses the built-in
            // aggregates' system commands.
            bare.node.gateway.decidesOperational.assert().isFalse()
            val manifest = bare.node.manifest
            // Its aggregates' lifecycle commands are listed, and none of them is operational.
            manifest.contexts.flatMap { it.aggregates }.flatMap { it.commands }.any { it.system }.assert().isTrue()
            manifest.operationalCommands().assert().isEmpty()
            val withJobs = manifest.copyWith(
                contexts = manifest.contexts.map { it.copyWith(commands = SystemCommands.jobs(it.name)) },
            )
            withJobs.operationalCommands().assert().containsExactlyInAnyOrderElementsOf(SystemCommands.JOBS)
            // The startup says so, naming them, unless an authorizer decides them or the node routes none.
            withJobs.refusedWithoutAuthorizer(decides = false).assert().contains(SystemCommands.JOBS.first())
            withJobs.refusedWithoutAuthorizer(decides = true).assert().isNull()
            manifest.refusedWithoutAuthorizer(decides = false).assert().isNull()
            val withRebuild = manifest.copyWith(
                contexts = manifest.contexts.map { context ->
                    context.copyWith(
                        aggregates = context.aggregates.map { aggregate ->
                            aggregate.copyWith(
                                commands = aggregate.commands + SystemCommands.rebuild(context.name, aggregate.name),
                            )
                        },
                    )
                },
            )
            withRebuild.operationalCommands().assert().containsExactly(SystemCommands.REBUILD_SNAPSHOT)
        }
    }

    @Test
    fun `an authorizer of another concern does not open the operator's routes`() {
        startHost(
            "wow.http.ops.enabled" to true,
            sources = listOf(HostTestApp::class.java, OneAccountRule::class.java),
        ).use { host ->
            host.node.gateway.decidesOperational.assert().isFalse()
            val refused = host.post("${OpsPaths.PARKED}/${OpsPaths.LIST}")
            refused.status.assert().isEqualTo(403)
            refused.body!!["detail"].asString().assert().contains("no CommandAuthorizer of the service decides")
        }
    }

    @Test
    fun `an owner-confined operator cannot see or act on another owner's parked aggregate`() {
        val alice = mapOf(
            DevelopmentHeaders.USER to "alice",
            DevelopmentHeaders.OWNER to "alice",
            DevelopmentHeaders.ROLES to "operator",
        )
        val bob = mapOf(
            DevelopmentHeaders.USER to "bob",
            DevelopmentHeaders.OWNER to "bob",
            DevelopmentHeaders.ROLES to "operator",
        )
        startHost(
            "spring.profiles.active" to "dev",
            "wow.http.ops.enabled" to true,
            "wow.subscription.retry.max-attempts" to 1,
            "wow.subscription.parked.max-retries" to 0,
            sources = listOf(
                HostTestApp::class.java,
                OperatorRoleConfig::class.java,
                AlwaysParkSubscription::class.java,
            ),
        ).use { host ->
            val aliceId = host.openAccount("alice", alice)
            val bobId = host.openAccount("bob", bob)
            val parkedIds = host.context.getBean(AlwaysParkSubscription::class.java).seen
            eventually { aliceId in parkedIds && bobId in parkedIds }

            // Alice lists only her own account, never Bob's.
            val listing = """{"subscription":"$BANK.always-park"}"""
            val aliceList = host.post("${OpsPaths.PARKED}/${OpsPaths.LIST}", listing, alice)
            aliceList.status.assert().isEqualTo(200)
            val listedIds = aliceList.body!!["entries"].toList().map { it["aggregate"]["id"].asString() }
            listedIds.assert().containsExactly(aliceId)

            // Alice's entry/retry/skip/mark-recoverable/apply-retry-spec on Bob's account all answer 404.
            val bobEntryBody = """{"subscription":"$BANK.always-park","context":"$BANK","aggregate":"account","tenantId":"${Caller.DEFAULT_TENANT}","id":"$bobId"}"""
            host.post("${OpsPaths.PARKED}/${OpsPaths.ENTRY}", bobEntryBody, alice).status.assert().isEqualTo(404)
            host.post("${OpsPaths.PARKED}/${OpsPaths.RETRY}", bobEntryBody, alice).status.assert().isEqualTo(404)
            host.post(
                "${OpsPaths.PARKED}/${OpsPaths.MARK_RECOVERABLE}",
                bobEntryBody.dropLast(1) + ""","recoverable":"unrecoverable"}""",
                alice,
            ).status.assert().isEqualTo(404)

            // Bob sees his own account.
            val bobEntry = host.post("${OpsPaths.PARKED}/${OpsPaths.ENTRY}", bobEntryBody, bob)
            bobEntry.status.assert().isEqualTo(200)
            val bobParkingId = bobEntry.body!!["parkingId"].asString()
            host.post(
                "${OpsPaths.PARKED}/${OpsPaths.SKIP}",
                bobEntryBody.dropLast(1) + ""","parkingId":"$bobParkingId"}""",
                alice,
            ).status.assert().isEqualTo(404)
        }
    }

    @Test
    fun `an access policy decides which operator reaches a parked aggregate, whatever their reach over the tenant`() {
        startHost(
            "spring.profiles.active" to "dev",
            "wow.http.ops.enabled" to true,
            "wow.subscription.retry.max-attempts" to 1,
            "wow.subscription.parked.max-retries" to 0,
            sources = listOf(
                HostTestApp::class.java,
                OperatorRoleConfig::class.java,
                AlwaysParkSubscription::class.java,
                TellersReadAccounts::class.java,
            ),
        ).use { host ->
            fun staff(roles: String) = mapOf(DevelopmentHeaders.USER to "staff", DevelopmentHeaders.ROLES to roles)
            val teller = staff("operator,teller")
            val id = host.openAccount("mona", teller)
            val entry = """{"subscription":"$BANK.always-park","context":"$BANK","aggregate":"account",""" +
                """"tenantId":"${Caller.DEFAULT_TENANT}","id":"$id"}"""
            fun act(action: String, caller: Map<String, String>) =
                host.post("${OpsPaths.PARKED}/$action", entry, caller).status
            eventually { act(OpsPaths.ENTRY, teller) == 200 }

            act(OpsPaths.RETRY, teller).assert().isIn(200, 202)
            // The policy lets an auditor read an account (403 on write) and hides it from any other operator (404).
            val auditor = staff("operator,auditor")
            act(OpsPaths.ENTRY, auditor).assert().isEqualTo(200)
            act(OpsPaths.RETRY, auditor).assert().isEqualTo(403)
            act(OpsPaths.ENTRY, staff("operator")).assert().isEqualTo(404)
            act(OpsPaths.RETRY, staff("operator")).assert().isEqualTo(404)
        }
    }

    @Test
    fun `two hosts over the same stores each go on with the listing the other began`() {
        fun start() = startHost(
            "spring.profiles.active" to "dev",
            "wow.http.ops.enabled" to true,
            "wow.subscription.parked.max-retries" to 0,
            sources = listOf(
                HostTestApp::class.java,
                OperatorRoleConfig::class.java,
                AlwaysParkSubscription::class.java,
                SharedStores::class.java,
            ),
        )
        val stores = SharedStores.BACKENDS.backends(BANK)
        val operator = mapOf(DevelopmentHeaders.USER to "olivia", DevelopmentHeaders.ROLES to "operator")
        start().use { one ->
            start().use { two ->
                runBlocking {
                    listOf("a-1", "a-2", "a-3").forEach { id ->
                        val ref = AggregateType(BANK, "account").ref(Caller.DEFAULT_TENANT, id)
                        stores.ledger.replace(
                            null,
                            ParkedAggregate(SubscriptionId(BANK, "always-park"), ref, 0, 1, "$id failed", 1L),
                        )
                    }
                }
                val shown = ArrayList<String>()
                var after = ""
                listOf(one, two, one).forEach { host ->
                    val listing = """{"subscription":"$BANK.always-park","limit":1$after}"""
                    val page = host.post("${OpsPaths.PARKED}/${OpsPaths.LIST}", listing, operator)
                    page.status.assert().describedAs("${page.body}").isEqualTo(200)
                    shown += page.body!!["entries"].toList().map { it["aggregate"]["id"].asString() }
                    val next = page.body["next"].takeUnless { it.isNull }?.asString()
                    after = if (next == null) "" else ""","after":"$next""""
                }
                shown.assert().containsExactly("a-1", "a-2", "a-3")
                after.assert().isEmpty()
                // Each sealed a cursor, with a key of its own that it recorded for the other.
                runBlocking { stores.leases.members(one.node.service, ListingKeys.MEMBERSHIP) }
                    .map { it.node.substringBeforeLast('/') }.assert()
                    .containsExactlyInAnyOrder(one.node.node, two.node.node)
            }
        }
    }

    /** Stores in memory that every host given them shares, as the nodes of a service share a database. */
    @Configuration(proxyBeanMethods = false)
    class SharedStores {
        @Bean
        fun sharedBackends(): BackendFactory = BACKENDS

        companion object {
            val BACKENDS = InMemoryBackends()
        }
    }

    @Configuration(proxyBeanMethods = false)
    class OperatorRoleConfig {
        @Bean
        fun operators(): CommandAuthorizer = CommandAuthorizer.operational { caller, _ ->
            if (caller.hasRole("operator") == true) {
                Authorization.Allowed
            } else {
                Authorization.Denied.of("Operator required.")
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    class AlwaysParkSubscription {
        val seen = CopyOnWriteArrayList<String>()

        @Bean
        fun alwaysPark(): SubscriptionFactory = SubscriptionFactory { context ->
            if (context.context == BANK) {
                listOf(
                    Subscription("always-park", SubscriptionFilter(BANK)) {
                        seen += it.ref.id
                        error("always fails")
                    },
                )
            } else {
                emptyList()
            }
        }
    }

    /** An application's authorizer of one account: it allows every other action, operational ones included. */
    @Configuration(proxyBeanMethods = false)
    class OneAccountRule {
        @Bean
        fun oneAccount(): CommandAuthorizer = CommandAuthorizer { _, action ->
            if (action.ref.id == "forbidden") Authorization.Denied.of("No one opens it.") else Authorization.Allowed
        }
    }
}
