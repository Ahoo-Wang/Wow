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

package me.ahoo.wow.ops.server

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.ops.api.OpsContext
import me.ahoo.wow.ops.api.parked.EntryAggregate
import me.ahoo.wow.ops.api.parked.EntryRetrySpec
import me.ahoo.wow.ops.api.parked.ParkedEntry
import me.ahoo.wow.ops.testing.ValidateWithLegacyStateTopics
import me.ahoo.wow.ops.testing.ValidateWithoutStateTopics
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.store.HostBackends
import me.ahoo.wow.test.server.wowServer
import org.junit.jupiter.api.Test

/** The ops service as its `application.yaml` configures it, on random ports. */
@OptIn(InternalWowApi::class, WowSpi::class) // Reads host properties and parks a test entry in ops's ledger.
class OpsServerTest {
    @Test
    fun `the server should run one node of the ops context, and describe its routes`() {
        // The public port serves the Manifest only when told to; the console needs none, its client being generated.
        startOps(MANIFEST_SERVED).use { ops ->
            val node = ops.context.getBean(ServiceNode::class.java)
            node.service.assert().isEqualTo("ops-service")
            node.isReady.assert().isTrue()
            node.hostedContexts.assert().containsExactly(OpsContext.NAME)
            // Ops keeps ledger publishing wired (auto) so LedgerCommands can still answer operator actions on
            // pre-existing ops rows, while LedgerPublisher's context guard prevents self-publishing (#10711).
            ops.context.getBean(WowProperties::class.java).ops.publish.enabled.assert()
                .isEqualTo(WowProperties.Switch.AUTO)
            node.ledgerPublisher.assert().isNotNull()
            val opsContext = ops.context.getBean(Manifest::class.java).contexts.single()
            opsContext.published.assert().isEmpty()
            node.topicRequirements.map { it.topic }.assert()
                .containsExactlyInAnyOrder("wow.ops.commands", "wow.ops.receipts")
            val aggregates = opsContext.aggregates
            aggregates.map { it.name }.assert().containsExactly(OpsContext.PARKED, OpsContext.TOPOLOGY)
            val parked = aggregates.single { it.name == OpsContext.PARKED }
            // A tenant's resource (decision D189), without lifecycle: it mirrors the owning service's ledger.
            parked.ownership.name.assert().isEqualTo(Ownership.TENANT.name)
            parked.lifecycle.assert().isEmpty()

            // The records are internal commands (X-63): the ledgers and the ops saga send them, no caller.
            parked.commands.filter { it.internal }.map { it.name }.assert()
                .containsExactlyInAnyOrder("RecordParked", "RecordResolved", "RecordActionRefused")

            val topology = aggregates.single { it.name == OpsContext.TOPOLOGY }
            topology.ownership.name.assert().isEqualTo(Ownership.TENANT.name)
            topology.lifecycle.assert().isEmpty()
            topology.commands.filter { it.internal }.map { it.name }.assert().containsExactly("SyncTopology")

            val manifest = ops.get("/wow/manifest", Who.OPERATOR).assertOk().json
            manifest["contexts"].values().map { it["name"].asString() }.assert().containsExactly(OpsContext.NAME)
            val paths = ops.get("/wow/openapi", Who.OPERATOR).assertOk().json["paths"].propertyNames().toList()
            paths.assert().contains(
                "/ops/parked/{id}/retry",
                "/ops/parked/{id}/skip",
                "/ops/parked/{id}/mark-recoverable",
                "/ops/parked/{id}/apply-retry-spec",
                "/ops/parked/{id}/state",
                "/ops/topology/{id}/remove-topology",
                "/ops/topology/{id}/state",
                "/ops/topology/snapshot/query",
            )
            paths.filter { "/record-" in it || "/sync-topology" in it }.assert().isEmpty()
            // The memory backend serves the snapshot queries itself, as the postgres profile's store does.
            ops.post(OpsContract.QUERY, """{"kind":"list","filter":{"op":"match-all"}}""", Who.OPERATOR)
                .status.assert().isEqualTo(OK)
        }
    }

    @Test
    fun `in development a request without a user is answered 401, the probes and the console's assets are not`() {
        // The memory backend serves its snapshot queries, as a console's local run reads them.
        startOps().use { ops ->
            // A command, a query and a route of the service's own.
            ops.post("/ops/parked/p-1/retry", "{}", Who.NOBODY).assertProblem(UNAUTHORIZED, "wow.auth.unauthenticated")
            ops.post(OpsContract.QUERY, """{"kind":"list","filter":{"op":"match-all"}}""", Who.NOBODY)
                .assertProblem(UNAUTHORIZED, "wow.auth.unauthenticated")
            ops.get("/ops/parked/p-1/state", Who.NOBODY).assertProblem(UNAUTHORIZED, "wow.auth.unauthenticated")
            ops.post("/wow/ops/parked/list", "{}", Who.NOBODY).assertProblem(UNAUTHORIZED, "wow.auth.unauthenticated")
            ops.get("/actuator/health/liveness", Who.NOBODY).status.assert().isEqualTo(OK)
            ops.get("/actuator/health/readiness", Who.NOBODY).status.assert().isNotEqualTo(UNAUTHORIZED)
            ops.get("/index.html", Who.NOBODY).status.assert().isNotEqualTo(UNAUTHORIZED)
        }
    }

    @Test
    fun `the ops service never self-publishes its own parked entries into ops parked`() {
        startOps("wow.ops.publish.enabled" to "true", "wow.ops.publish.interval" to "1h").use { ops ->
            val node = ops.context.getBean(ServiceNode::class.java)
            val publisher = checkNotNull(node.ledgerPublisher)
            val ledger = ops.server.bean<HostBackends>().contexts.getValue(OpsContext.NAME).ledger
            val sub = SubscriptionId(OpsContext.NAME, "ParkedOperationSaga.onParkedChanged")
            val ownRef = AggregateType(OpsContext.NAME, OpsContext.PARKED).ref(Caller.PLATFORM_TENANT, "self-1")
            runBlocking {
                ParkedAggregates(ledger).park(
                    ParkedAggregate(sub, ownRef, 0, 1, "simulated ops saga failure", 1_700_000_000_000L),
                )
                // Run two deterministic scans with the publisher open: neither may publish ops's own parked entry.
                publisher.scan()
                publisher.scan()
            }
            ops.topics.messages("wow.ops.commands").assert().isEmpty()
            ops.post(OpsContract.QUERY, """{"kind":"list","filter":{"op":"match-all"}}""", Who.OPERATOR)
                .assertOk().ids.assert().isEmpty()
        }
    }

    @Test
    fun `recording parked entries and syncing topology writes nothing to ops state topics`() {
        startOps().use { ops ->
            val id = ops.publish(
                ParkedEntry(
                    service = "shop-service",
                    context = "shop",
                    subscription = "OrderProjection",
                    aggregate = EntryAggregate("shop", "order", "t1", "order-1"),
                    parkingId = OpsContract.PARKING,
                    fromVersion = 1,
                    reason = "java.io.IOException: downstream timeout",
                    failedAt = 1_700_000_000_000L,
                    retrySpec = EntryRetrySpec(maxRetries = 10, initialBackoff = "10s", claimTtl = "5m"),
                    recoverable = "recoverable",
                    status = "scheduled",
                    recordedAt = 1_700_000_000_000L,
                ),
            )
            eventually("parked entry and ops topology snapshots recorded") {
                ops.get("/ops/parked/$id/state", Who.VIEWER).status == OK &&
                    ops.get("/ops/topology/ops/state", Who.VIEWER).status == OK
            }
            ops.topics.messages("wow.ops.parked.state").assert().isEmpty()
            ops.topics.messages("wow.ops.topology.state").assert().isEmpty()
        }
    }

    @Test
    fun `ops starts under ddl validate whether legacy ops state topics are absent or already exist`() {
        wowServer(
            OpsServer::class.java,
            listOf("dev"),
            mapOf("wow.log.partitions" to 2),
            listOf(ValidateWithoutStateTopics::class.java),
        ).use { server ->
            server.bean<ServiceNode>().isReady.assert().isTrue()
        }
        wowServer(
            OpsServer::class.java,
            listOf("dev"),
            mapOf("wow.log.partitions" to 2),
            listOf(ValidateWithLegacyStateTopics::class.java),
        ).use { server ->
            server.bean<ServiceNode>().isReady.assert().isTrue()
        }
    }

    private companion object {
        const val OK = 200
        const val NOT_FOUND = 404
        const val UNAUTHORIZED = 401

        val MANIFEST_SERVED: Pair<String, Any> = "wow.http.manifest.enabled" to true
    }
}
