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

package me.ahoo.wow.benchmark.load

import com.sun.net.httpserver.HttpServer
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.runtime.cluster.Hrw
import me.ahoo.wow.spi.log.Partitioner
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies exact parity between [PartitionRouter] and Wow's [Partitioner] + [Hrw], direct owner routing in
 * [Targets], [OpenLoop], and [ClosedLoop], graceful fallback when an owning node is down, and backward-compatible
 * `round-robin` behavior + JSON `meta` reporting.
 */
@OptIn(InternalWowApi::class)
class PartitionRouterTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `matches Wow Partitioner and Hrw owner identically across 10,000 account IDs`() {
        val nodeIds = listOf("node-1", "node-2", "node-3")
        val partitions = 64
        val accountType = AggregateType(TransferApi.CONTEXT, TransferApi.AGGREGATE)
        val router = PartitionRouter(nodeIds = nodeIds, partitions = partitions)

        PartitionRouter.DEFAULT_TENANT.assert().isEqualTo(Caller.DEFAULT_TENANT)

        val wowAssignment = Hrw.assignment(nodeIds, partitions)
        val perPartitionOwners = (0 until partitions).map { router.ownerIndexOfPartition(it) }
        perPartitionOwners.count { it == 0 }.assert().isEqualTo(22)
        perPartitionOwners.count { it == 1 }.assert().isEqualTo(21)
        perPartitionOwners.count { it == 2 }.assert().isEqualTo(21)
        for (partition in 0 until partitions) {
            nodeIds[perPartitionOwners[partition]].assert().isEqualTo(wowAssignment[partition])
        }

        for (index in 0 until 10_000) {
            val id = accountId(index)
            val ref = accountType.ref(Caller.DEFAULT_TENANT, id)
            val wowPartition = Partitioner.partitionOf(ref, partitions)
            val wowOwner = requireNotNull(wowAssignment[wowPartition])

            router.partitionOf(id).assert().isEqualTo(wowPartition)
            router.ownerNodeId(id).assert().isEqualTo(wowOwner)
            router.ownerIndex(id).assert().isEqualTo(nodeIds.indexOf(wowOwner))
        }
    }

    @Test
    fun `matches Wow Partitioner and Hrw across partition counts, node sets, and Unicode IDs`() {
        val accountType = AggregateType(TransferApi.CONTEXT, TransferApi.AGGREGATE)
        val nodeSets = listOf(
            listOf("node-1"),
            listOf("node-1", "node-2"),
            listOf("node-3", "node-1", "node-2"),
            listOf("app-a", "app-b", "app-c", "app-d", "app-e"),
        )
        val sampleIds = listOf(
            "acc-0000000",
            "acc-0099999",
            "account/with/slashes",
            "caf\u00E9-42",
            "\u4E2D\u6587-\uD83D\uDE80",
            "a",
            "A",
        )
        for (partitions in listOf(1, 4, 16, 64, 256, 4096)) {
            for (nodes in nodeSets) {
                val router = PartitionRouter(nodeIds = nodes, partitions = partitions)
                val wowAssignment = Hrw.assignment(nodes, partitions)
                for (partition in 0 until partitions) {
                    nodes[router.ownerIndexOfPartition(partition)].assert().isEqualTo(wowAssignment[partition])
                }
                for (id in sampleIds) {
                    val ref = accountType.ref(Caller.DEFAULT_TENANT, id)
                    val wowPartition = Partitioner.partitionOf(ref, partitions)
                    val wowOwner = requireNotNull(Hrw.owner(wowPartition, nodes, partitions))
                    PartitionRouter.partitionOf(
                        TransferApi.CONTEXT,
                        TransferApi.AGGREGATE,
                        Caller.DEFAULT_TENANT,
                        id,
                        partitions,
                    ).assert().isEqualTo(wowPartition)
                    router.partitionOf(id).assert().isEqualTo(wowPartition)
                    router.ownerNodeId(id).assert().isEqualTo(wowOwner)
                    router.ownerIndex(id).assert().isEqualTo(nodes.indexOf(wowOwner))
                }
            }
        }
    }

    @Test
    fun `partition-aware Targets routes keyed scenarios to exact owner and E4-list round-robin`() {
        val nodeIds = listOf("node-1", "node-2", "node-3")
        val router = PartitionRouter(nodeIds)
        val received = List(3) { ConcurrentLinkedQueue<String>() }
        val servers = List(3) { nodeIdx -> startStubServer(received[nodeIdx]) }
        val bases = servers.map { URI.create("http://127.0.0.1:${it.address.port}") }
        val client = Client(HttpClient.newHttpClient())
        try {
            val targets = Targets(bases, router = router)

            // Keyed scenarios (E1, E1-large, E2, E3, E4-state) route directly to the owning node of `account`.
            for (account in 0 until 30) {
                val expectedNode = router.ownerIndex(accountId(account))
                targets.pick(index = 0L, aggregateId = accountId(account)).assert().isEqualTo(expectedNode)
                targets.run(Scenario.E1, client, 0L, account, account).join().assert().isNull()
                targets.run(Scenario.E1_LARGE, client, 0L, account, account).join().assert().isNull()
                targets.run(Scenario.E2, client, 0L, account, account).join().assert().isNull()
                val other = (account + 7) % 30
                targets.run(Scenario.E3, client, 0L, account, other).join().assert().isNull()
                targets.run(Scenario.E4_STATE, client, 0L, account, account).join().assert().isNull()
            }

            // Every single keyed request landed on the exact owner of the aggregate in its URI path.
            for (nodeIdx in 0 until 3) {
                received[nodeIdx].isNotEmpty().assert().isTrue()
                for (path in received[nodeIdx]) {
                    val id = path.removePrefix("/transfer/account/").substringBefore('/')
                    router.ownerIndex(id).assert().isEqualTo(nodeIdx)
                }
                received[nodeIdx].clear()
            }

            // Unkeyed E4-list query distributes round-robin across all targets even when partition-aware.
            for (i in 0L until 9L) {
                targets.run(Scenario.E4_LIST, client, index = i, account = 0, other = 0).join().assert().isNull()
            }
            received.map { it.size }.assert().containsExactly(3, 3, 3)
        } finally {
            servers.forEach { it.stop(0) }
        }
    }

    @Test
    fun `partition-aware Targets falls back gracefully to round-robin when owning node is down`() {
        val nodeIds = listOf("node-1", "node-2", "node-3")
        val router = PartitionRouter(nodeIds)
        val received = List(3) { ConcurrentLinkedQueue<String>() }
        val up0 = startStubServer(received[0])
        val held = Socket().apply { bind(InetSocketAddress("127.0.0.1", 0)) }
        val up2 = startStubServer(received[2])
        val bases = listOf(
            URI.create("http://127.0.0.1:${up0.address.port}"),
            URI.create("http://127.0.0.1:${held.localPort}"),
            URI.create("http://127.0.0.1:${up2.address.port}"),
        )
        val client = Client(HttpClient.newHttpClient())
        try {
            val targets = Targets(bases, router = router)
            val ownedBy0 = (0 until 100).first { router.ownerIndex(accountId(it)) == 0 }
            val ownedBy1 = (0 until 100).first { router.ownerIndex(accountId(it)) == 1 }
            val ownedBy2 = (0 until 100).first { router.ownerIndex(accountId(it)) == 2 }

            // First call to down owner (node-2) triggers ConnectException, marks node-2 down, and reroutes cleanly.
            targets.run(Scenario.E1, client, index = 0L, account = ownedBy1, other = ownedBy1).join().assert().isNull()
            targets.rerouted.get().assert().isEqualTo(1L)

            // Subsequent calls for accounts owned by down node-2 fall back to live nodes without another reroute.
            targets.pick(index = 0L, aggregateId = accountId(ownedBy1)).assert().isEqualTo(0)
            targets.pick(index = 1L, aggregateId = accountId(ownedBy1)).assert().isEqualTo(2)
            targets.run(Scenario.E1, client, index = 2L, account = ownedBy1, other = ownedBy1).join().assert().isNull()
            targets.rerouted.get().assert().isEqualTo(1L)

            // Live owners (node-1 and node-3) still receive their own accounts directly.
            targets.pick(index = 2L, aggregateId = accountId(ownedBy0)).assert().isEqualTo(0)
            targets.pick(index = 0L, aggregateId = accountId(ownedBy2)).assert().isEqualTo(2)
            targets.run(Scenario.E1, client, index = 2L, account = ownedBy0, other = ownedBy0).join().assert().isNull()
            targets.run(Scenario.E1, client, index = 0L, account = ownedBy2, other = ownedBy2).join().assert().isNull()
            received[0].any { it.contains(accountId(ownedBy0)) }.assert().isTrue()
            received[2].any { it.contains(accountId(ownedBy2)) }.assert().isTrue()

            // After cooldown expires (cooldownNanos = 0), the owning node is tried again.
            val shortCooldown = Targets(bases, cooldownNanos = 0L, router = router)
            shortCooldown.run(Scenario.E1, client, index = 0L, account = ownedBy1, other = ownedBy1).join()
                .assert().isNull()
            shortCooldown.pick(index = 0L, aggregateId = accountId(ownedBy1)).assert().isEqualTo(1)
        } finally {
            up0.stop(0)
            held.close()
            up2.stop(0)
        }
    }

    @Test
    fun `OpenLoop routes 100 percent of requests to owners in partition-aware mode and records meta`() {
        val router = PartitionRouter(listOf("node-1", "node-2", "node-3"))
        val received = List(3) { ConcurrentLinkedQueue<String>() }
        val servers = List(3) { idx -> startStubServer(received[idx]) }
        val bases = servers.map { URI.create("http://127.0.0.1:${it.address.port}") }
        val client = Client(HttpClient.newHttpClient())
        try {
            val runOut = tempDir.resolve("run-partition-aware").toFile()
            val runOptions = Options.parse(
                listOf(
                    "--scenario=E1",
                    "--rate=60",
                    "--warm-up=0",
                    "--measure=1",
                    "--accounts=60",
                    "--routing=partition-aware",
                    "--node-ids=node-1,node-2,node-3",
                    "--partitions=64",
                    "--out=${runOut.absolutePath}",
                    "--meta=nodes=3",
                ),
            )
            run(client, bases, runOptions).assert().isEqualTo(0)
            assertAllRoutedToOwner(router, received)

            val resultJson = runOut.resolve("result.json").readText()
            resultJson.assert().contains(""""routing": "partition-aware"""")
            resultJson.assert().contains(""""nodes": "3"""")
        } finally {
            servers.forEach { it.stop(0) }
        }
    }

    @Test
    fun `ClosedLoop routes 100 percent of requests to owners in partition-aware mode and records meta`() {
        val router = PartitionRouter(listOf("node-1", "node-2", "node-3"))
        val received = List(3) { ConcurrentLinkedQueue<String>() }
        val servers = List(3) { idx -> startStubServer(received[idx]) }
        val bases = servers.map { URI.create("http://127.0.0.1:${it.address.port}") }
        val client = Client(HttpClient.newHttpClient())
        try {
            val satOut = tempDir.resolve("sat-partition-aware").toFile()
            val satOptions = Options.parse(
                listOf(
                    "--scenario=E1",
                    "--concurrencies=3",
                    "--warm-up=0",
                    "--step=1",
                    "--accounts=60",
                    "--routing=partition-aware",
                    "--node-ids=node-1,node-2,node-3",
                    "--out=${satOut.absolutePath}",
                ),
            )
            saturate(client, bases, satOptions).assert().isEqualTo(0)
            assertAllRoutedToOwner(router, received)

            val satJson = satOut.resolve("saturation.json").readText()
            satJson.assert().contains(""""routing": "partition-aware"""")
        } finally {
            servers.forEach { it.stop(0) }
        }
    }

    private fun assertAllRoutedToOwner(router: PartitionRouter, received: List<ConcurrentLinkedQueue<String>>) {
        var total = 0
        for (nodeIdx in received.indices) {
            for (path in received[nodeIdx]) {
                val id = path.removePrefix("/transfer/account/").substringBefore('/')
                router.ownerIndex(id).assert().isEqualTo(nodeIdx)
                total++
            }
        }
        (total > 0).assert().isTrue()
    }

    @Test
    fun `round-robin mode remains the default, preserves existing distribution, and records round-robin in meta`() {
        val hits = List(3) { AtomicInteger() }
        val seenIdsByNode = List(3) { ConcurrentHashMap.newKeySet<String>() }
        val servers = List(3) { idx ->
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/") { exchange ->
                    exchange.requestBody.readBytes()
                    hits[idx].incrementAndGet()
                    seenIdsByNode[idx] += exchange.requestURI.path.removePrefix("/transfer/account/")
                        .substringBefore('/')
                    val body = """{"status":"succeeded","version":1}""".toByteArray()
                    exchange.sendResponseHeaders(TransferApi.OK, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
                start()
            }
        }
        val bases = servers.map { URI.create("http://127.0.0.1:${it.address.port}") }
        val client = Client(HttpClient.newHttpClient())
        try {
            // Default routingConfig is round-robin with null router.
            val defaultRouting = routingConfig(Options.parse(emptyList()), bases)
            defaultRouting.mode.assert().isEqualTo(RoutingMode.ROUND_ROBIN)
            defaultRouting.router.assert().isNull()

            // Round-robin Targets ignores aggregate ownership and rotates strictly by index.
            val targets = Targets(bases)
            (0L until 6L).map { targets.pick(it, accountId(0)) }.assert().containsExactly(0, 1, 2, 0, 1, 2)

            // Open-loop run with default options hits all 3 nodes evenly and writes "routing": "round-robin".
            val runOut = tempDir.resolve("run-round-robin").toFile()
            val runOptions = Options.parse(
                listOf(
                    "--scenario=E1",
                    "--rate=60",
                    "--warm-up=0",
                    "--measure=1",
                    "--distribution=single",
                    "--accounts=10",
                    "--out=${runOut.absolutePath}",
                ),
            )
            run(client, bases, runOptions).assert().isEqualTo(0)
            hits.all { it.get() > 0 }.assert().isTrue()
            // Even with a single account key, round-robin sends it to all 3 targets.
            seenIdsByNode.all { accountId(0) in it }.assert().isTrue()
            runOut.resolve("result.json").readText().assert().contains(""""routing": "round-robin"""")

            // Closed-loop saturate with default options writes "routing": "round-robin".
            val satOut = tempDir.resolve("sat-round-robin").toFile()
            val satOptions = Options.parse(
                listOf(
                    "--scenario=E1",
                    "--concurrencies=3",
                    "--warm-up=0",
                    "--step=1",
                    "--accounts=10",
                    "--out=${satOut.absolutePath}",
                ),
            )
            saturate(client, bases, satOptions).assert().isEqualTo(0)
            satOut.resolve("saturation.json").readText().assert().contains(""""routing": "round-robin"""")
        } finally {
            servers.forEach { it.stop(0) }
        }
    }

    @Test
    fun `routingConfig and PartitionRouter validate options and default node ids cleanly`() {
        val bases = listOf(
            URI.create("http://127.0.0.1:18081"),
            URI.create("http://127.0.0.1:18082"),
            URI.create("http://127.0.0.1:18083"),
        )
        val defaulted = routingConfig(Options.parse(listOf("--routing=partition-aware")), bases)
        defaulted.mode.assert().isEqualTo(RoutingMode.PARTITION_AWARE)
        defaulted.router!!.nodeIds.assert().containsExactly("node-1", "node-2", "node-3")
        defaulted.router.partitions.assert().isEqualTo(64)

        val custom = routingConfig(
            Options.parse(listOf("--routing=partition-aware", "--node-ids=a,b,c", "--partitions=256")),
            bases,
        )
        custom.router!!.nodeIds.assert().containsExactly("a", "b", "c")
        custom.router.partitions.assert().isEqualTo(256)

        // Passing --node-ids in round-robin mode is accepted (e.g. from remote-bench.sh) and keeps router null.
        val rrWithNodes = routingConfig(
            Options.parse(listOf("--routing=round-robin", "--node-ids=node-1,node-2,node-3")),
            bases,
        )
        rrWithNodes.mode.assert().isEqualTo(RoutingMode.ROUND_ROBIN)
        rrWithNodes.router.assert().isNull()

        assertThrows<IllegalArgumentException> {
            routingConfig(Options.parse(listOf("--routing=bogus")), bases)
        }
        assertThrows<IllegalArgumentException> {
            routingConfig(Options.parse(listOf("--routing=partition-aware", "--node-ids=node-1,node-2")), bases)
        }
        assertThrows<IllegalArgumentException> {
            routingConfig(Options.parse(listOf("--routing=partition-aware", "--partitions=63")), bases)
        }
        assertThrows<IllegalArgumentException> {
            routingConfig(Options.parse(listOf("--routing=partition-aware", "--partitions=8192")), bases)
        }
        assertThrows<IllegalArgumentException> {
            PartitionRouter(listOf("node-1", "node-1"))
        }
        assertThrows<IllegalArgumentException> {
            Targets(bases, router = PartitionRouter(listOf("node-1", "node-2")))
        }
    }

    private fun startStubServer(recordedPaths: ConcurrentLinkedQueue<String>): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                val reqBody = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
                val path = exchange.requestURI.path
                recordedPaths += path
                val respBody = when {
                    path.endsWith("/prepare") -> {
                        val to = Json.string(reqBody, "to") ?: "acc-0000000"
                        """{"status":"succeeded","version":1,"id":"$to"}"""
                    }
                    path.endsWith("/state") -> """{"version":1}"""
                    else -> """{"status":"succeeded","version":1}"""
                }.toByteArray()
                exchange.sendResponseHeaders(TransferApi.OK, respBody.size.toLong())
                exchange.responseBody.use { it.write(respBody) }
            }
            start()
        }
}
