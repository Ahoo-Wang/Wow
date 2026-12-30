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

package me.ahoo.wow.migrate

import kotlinx.coroutines.flow.toList
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.migrate.UnstorableTextsTest.Companion.order
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseStore
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path

internal abstract class MigrateDataFixtures {
    @TempDir
    lateinit var directory: Path

    protected val output = ByteArrayOutputStream()
    protected val source = InMemoryNineXEventSource(NineXExample.streams())
    protected val log = InMemoryEventLog(4)

    /** The log a run writes to, when not [log]: one that fails as a test needs. */
    protected var target: EventLog? = null
    protected var closed = false
    protected var passes = 0

    protected var nineX: NineXEventSource = source
    protected var nineXSnapshots: NineXSnapshotSource = InMemoryNineXSnapshotSource(NineXExample.snapshots(), source)
    protected val store = InMemorySnapshotStore()

    /** The V10 snapshot store the run writes to: [store], unless a case puts another in its place. */
    protected var snapshotStore: SnapshotStore = store
    protected val prepared = InMemoryNineXReservationSource()
    protected var nineXReservations: NineXReservationSource = prepared
    protected val reservationStore = InMemoryReservationStore()
    protected val checkpointStore = InMemoryCheckpointStore()
    protected var nineXCompensation: NineXCompensationSource? = null
    protected val ledger = InMemoryFailureLedger()
    protected val exportTarget = InMemoryNineXEventTarget(source)
    protected val checkpointTable = InMemoryCheckpointTable()
    protected val leaseClock = MovableClock(System.currentTimeMillis())
    protected val leaseStore = InMemoryLeaseStore(leaseClock)

    protected val connections = object : MigrationConnections {
        override val source: NineXEventSource get() = nineX

        override val snapshots: NineXSnapshotSource get() = nineXSnapshots

        override suspend fun logOf(context: String): EventLog = target ?: log

        override suspend fun snapshotStoreOf(context: String): SnapshotStore = snapshotStore

        override val reservations: NineXReservationSource get() = nineXReservations

        override suspend fun reservationStore(): ReservationStore = reservationStore

        override suspend fun reservationBatchOps(): ReservationBatchOps =
            OneByOneReservationBatchOps(reservationStore())

        override suspend fun checkpointStore(): CheckpointStore = checkpointStore

        override val compensation: NineXCompensationSource? get() = nineXCompensation

        override suspend fun failureLedger(): FailureLedger = ledger

        override val nineXTarget: NineXEventTarget get() = exportTarget

        override suspend fun checkpointTable(): CheckpointTable = checkpointTable

        override suspend fun leaseStore(): LeaseStore = leaseStore

        override fun close() {
            closed = true
        }
    }

    protected fun config(
        map: String = NineXExample.MAP_TEXT,
        createIndex: Boolean = false,
        checkpoint: String = "migrate-data.checkpoint.json",
        manifests: String = "\"manifests\": [\"manifest.json\"],",
        pageSize: Int = 500,
    ): Path {
        Files.writeString(directory.resolve("migration-map.json"), map)
        Files.writeString(directory.resolve("manifest.json"), NineXExample.MANIFEST_TEXT)
        return directory.resolve("migrate-data.json").also {
            Files.writeString(
                it,
                """
                {
                  "map": "migration-map.json",
                  $manifests
                  "checkpoint": "$checkpoint",
                  "source": { "uri": "mongodb://localhost:27017", "database": "example_db",
                              "createCommitTimeIndex": $createIndex },
                  "target": { "type": "postgres", "jdbcUrl": "jdbc:postgresql://localhost:5432/wow" },
                  "partitions": { "example": 4 },
                  "pollIntervalMillis": 1,
                  "pageSize": $pageSize
                }
                """.trimIndent(),
            )
        }
    }

    /** [config], its target a MongoDB one. */
    protected fun mongo(config: Path): String {
        val text = Files.readString(config).replace(
            """"type": "postgres", "jdbcUrl": "jdbc:postgresql://localhost:5432/wow"""",
            """"type": "mongo", "uri": "mongodb://localhost:27017", "database": "v10"""",
        )
        Files.writeString(config, text)
        return config.toString()
    }

    /** How a command forces the files it writes itself, the map draft. */
    protected var files: DurableFiles = DurableFiles()

    /** The clock a command reads when it starts. */
    protected var clock: () -> Long = System::currentTimeMillis

    protected fun run(vararg args: String, running: () -> Boolean = { true }): Int =
        MigrateData(PrintStream(output, true), { _, _ -> connections }, running, files = files, clock = clock)
            .run(args.toList())

    protected val printed: String get() = output.toString()

    /** Adds the key [key] of the 9.x `PrepareKey` order_no, whose value is the JSON [value]. */
    protected fun prepare(key: String, value: String, ttlAt: Long? = NineXPreparedKey.TTL_FOREVER) {
        prepared.add(NineXPreparedKey("order_no", key, WowJson.mapper.readTree(value), ttlAt))
    }

    /**
     * Adds three keys 9.x holds for good and no single owner has ([reserving]'s orderId): by each key, why. One's value
     * names none, one's owner has no stream, and one's owner is in two tenants.
     */
    protected fun ownerlessKeys(): Map<String, String> {
        listOf("tenant-a", "tenant-b").forEach { tenant ->
            source.add(order("order-2") { copy(id = "s-$tenant", aggregateId = aggregateId.copy(tenantId = tenant)) })
        }
        prepare("NO-1", """{"other":1}""")
        prepare("NO-2", """{"orderId":"missing"}""")
        prepare("NO-3", """{"orderId":"order-2"}""")
        return mapOf(
            "NO-1" to "its value has no id at orderId",
            "NO-2" to "no 9.x stream of example-service.order has the id missing",
            "NO-3" to "the id order-2 of example-service.order is in the tenants [tenant-a, tenant-b]",
        )
    }

    /** [map] with the `PrepareKey` order_no of its orders, whose values hold the owner's id at [ownerId]. */
    protected fun reserving(map: String = NineXExample.MAP_TEXT, ownerId: String = "orderId"): String = map.replace(
        "\"to\": \"example.order\",",
        "\"to\": \"example.order\", \"reservations\": [{ \"from\": \"order_no\", \"namespace\": \"order.no\", " +
            "\"ownerId\": \"$ownerId\" }],",
    )

    /** [map] leaving out the streams of the order [id]. */
    protected fun excluding(id: String, map: String = NineXExample.MAP_TEXT): String = map.replaceFirst(
        "\"format\": 1,",
        "\"format\": 1, \"excluded\": [{ \"aggregate\": \"example-service.order\", \"stream\": \"$id\", " +
            "\"reason\": \"A 9.x defect\" }],",
    )
}
