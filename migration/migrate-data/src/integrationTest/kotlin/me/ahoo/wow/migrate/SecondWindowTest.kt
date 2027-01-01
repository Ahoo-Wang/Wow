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

import com.mongodb.client.MongoDatabase
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.spi.log.AppendIds
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.types.ObjectId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path

/**
 * #10402: a second cut-over window over the first one's checkpoint, by the commands the offline switch lists alone.
 * 9.x served again in between: what it committed is imported, and `compare` does not pass while the log misses it,
 * though no 9.x snapshot is newer (9.x's `version_offset` strategy).
 */
class SecondWindowTest {
    @TempDir
    lateinit var directory: Path

    private val output = ByteArrayOutputStream()
    private val nineX: MongoDatabase = NineXMongoStore.example()
    private val database = "wow_v10_window_${nineX.name}"
    private val log = MongoEventLog(NineXMongoStore.client, database, NineXExample.CONTEXT, PARTITIONS)
    private val converter = StreamConverter(NineXExample.plan) { NineXExample.IMPORTED_AT }
    private val order = NineXExample.stream("order-stream-v1.json").aggregateId
    private val orderRef = NineXExample.orderModel.type.ref(order.tenantId, order.id)
    private val newCartRef = NineXExample.cartModel.type.ref(order.tenantId, NEW_CART)

    private val config: String by lazy {
        Files.writeString(directory.resolve("migration-map.json"), NineXExample.MAP_TEXT)
        Files.writeString(directory.resolve("manifest.json"), NineXExample.MANIFEST_TEXT)
        directory.resolve("migrate-data.json").also {
            Files.writeString(
                it,
                """
                {
                  "map": "migration-map.json",
                  "manifests": ["manifest.json"],
                  "source": { "uri": "${WowContainers.mongoUrl}", "database": "${nineX.name}", "createCommitTimeIndex": true },
                  "final": { "maxTailAgeMillis": 1 },
                  "target": { "type": "mongo", "uri": "${WowContainers.mongoUrl}", "database": "$database" },
                  "partitions": { "${NineXExample.CONTEXT}": $PARTITIONS }
                }
                """.trimIndent(),
            )
        }.toString()
    }

    private fun run(vararg args: String): Int {
        output.reset()
        return MigrateData(PrintStream(output, true)).run(listOf(args.first(), "--config", config) + args.drop(1))
    }

    private fun ok(vararg args: String) {
        run(*args).assert().describedAs("$output").isEqualTo(MigrateData.OK)
    }

    private fun versions(ref: AggregateRef): List<Int> = runBlocking { log.read(ref).toList().map { it.version } }

    private fun firstWindow() {
        ok("import")
        ok("compare")
        versions(orderRef).assert().containsExactly(1, 2, 3, 4)
    }

    /** 9.x goes on: the order is received (version 5) and a new cart is created, neither with a snapshot. */
    private fun nineXWrites() {
        val now = System.currentTimeMillis()
        NineXMongoStore.insert(nineX, NineXMongoStore.received(NineXExample.resource("order-stream-v4.json"), now))
        NineXMongoStore.insert(nineX, NineXExample.resource("cart-stream-v1.json")) {
            it.append("_id", "new-cart-stream").append("aggregateId", NEW_CART).append("commandId", "new-cart-command")
                .append("requestId", "new-cart-command").append("createTime", now)
        }
    }

    /**
     * V10 commits version 5 of the order, by [command], in an append of its own: at [commitTime], or, when null, a
     * second after version 4.
     */
    private fun v10Writes(command: String, event: EventRecord, commitTime: Long? = null): EventStreamRecord {
        val last = converter.convert(NineXExample.stream("order-stream-v4.json"))
        val written = last.copyWith(
            version = 5,
            commandId = command,
            requestId = command,
            commandType = "example.order.PayOrder",
            commitTime = commitTime ?: (last.commitTime + 1_000),
            events = listOf(event),
            appendId = AppendIds.next(),
        )
        runBlocking { log.append(written) }.assert().isInstanceOf(AppendOutcome.Committed::class.java)
        return written
    }

    @Test
    fun `the import of a second window brings in what 9x committed since the first`() {
        firstWindow()
        nineXWrites()
        ok("check")
        ok("import")
        versions(orderRef).assert().containsExactly(1, 2, 3, 4, 5)
        versions(newCartRef).assert().containsExactly(1)
        ok("compare")
        ok("import")
        versions(orderRef).assert().containsExactly(1, 2, 3, 4, 5)
    }

    @Test
    fun `compare does not pass while the log misses a stream 9x committed, though the tail never ran`() {
        firstWindow()
        nineXWrites()
        run("compare").assert().describedAs("$output").isEqualTo(MigrateData.DIFFERS)
        output.toString().assert()
            .contains("MISSING example-service.order $order v5: 9.x stream received-stream")
            .contains("MISSING example-service.cart (0)/$NEW_CART v1: 9.x stream new-cart-stream")
    }

    @Test
    fun `where a tail ran in the first window, the second one's compare and import see past where it read`() {
        ok("import")
        ok("tail", "--once")
        ok("compare")
        nineXWrites()
        run("compare").assert().describedAs("$output").isEqualTo(MigrateData.DIFFERS)
        output.toString().assert().contains("MISSING example-service.order $order v5: 9.x stream received-stream")
        ok("import")
        versions(orderRef).assert().containsExactly(1, 2, 3, 4, 5)
        ok("compare")
    }

    @Test
    fun `cutting over again after a rollback by export imports what 9x committed since`() {
        firstWindow()
        v10Writes("v10-pay", EventRecord("example.order.OrderPaid", 1, """{"amount":12.50,"paid":true}"""))
        ok("export")
        val v5 = NineXExample.resource("order-stream-v4.json").replace("\"version\":4", "\"version\":5")
        NineXMongoStore.insert(nineX, NineXMongoStore.received(v5, System.currentTimeMillis()))
        ok("import")
        versions(orderRef).assert().containsExactly(1, 2, 3, 4, 5, 6)
        ok("compare")
    }

    /**
     * The import reads V10's own commit back from its 9.x copy, and derives another append id for it than the one V10
     * gave it: by its command it is the same commit, passed over and written once.
     */
    @Test
    fun `cutting over again after a rollback by export passes over what V10 wrote itself`() {
        firstWindow()
        val paid = EventRecord("example.order.OrderPaid", 1, """{"amount":12.50,"paid":true}""")
        val written = v10Writes("v10-pay", paid, commitTime = System.currentTimeMillis())
        ok("export")
        ok("import")
        output.toString().assert().contains("were already in the log")
        versions(orderRef).assert().containsExactly(1, 2, 3, 4, 5)
        val held = runBlocking { log.read(orderRef, fromVersion = 5).toList() }.single()
        held.commandId.assert().isEqualTo("v10-pay")
        held.appendId.assert().isEqualTo(written.appendId)
        ok("compare")
    }

    @Test
    fun `a version V10 wrote itself since stops the import by name`() {
        firstWindow()
        nineXWrites()
        v10Writes("v10-receive", EventRecord("example.order.OrderReceived", 1, "{}"))
        run("import").assert().isEqualTo(MigrateData.FAILED)
        output.toString().assert().contains("received-stream")
    }

    /** One read of the store, by what each number is, not how it was written; nothing of an excluded instance is read. */
    @Test
    fun `what 9x committed since a moment is read by instance, and a commit time that is no number is refused`() {
        val source = MongoNineXEventSource(nineX)
        val aggregate = NineXAggregate("example-service", "order")
        val now = System.currentTimeMillis()
        fun insert(id: String, version: Any, createTime: Any?) {
            NineXMongoStore.insert(nineX, NineXExample.resource("order-stream-v4.json")) {
                it.append("_id", "$id-$version").append("aggregateId", id).append("commandId", "c-$id-$version")
                    .append("requestId", "r-$id-$version").append("version", version).append("createTime", createTime)
            }
        }
        insert("mixed", 1, now - 1)
        insert("mixed", 2.0, now)
        insert("mixed", 10L, now + 2)
        insert("mixed", 9, now + 1)
        insert("broken", 1, null)
        val latest = LatestStream("mixed-10", NineXAggregateId("mixed", "(0)"), "c-mixed-10", 10, now + 2)
        source.changedSince(aggregate, now, setOf("broken")).assert()
            .isEqualTo(mapOf(latest.aggregateId to NineXChange(fromVersion = 2, streams = 3, latest)))
        assertThrows<MigrationException> { source.changedSince(aggregate, now, emptySet()) }.message.assert()
            .isEqualTo("9.x stream broken-1 has no createTime.")
    }

    @Test
    fun `a second import refuses a stream whose tenantId is an ObjectId`() {
        firstWindow()
        val objectId = ObjectId("65f0c0c0c0c0c0c0c0c0c0c0")
        val now = System.currentTimeMillis()
        NineXMongoStore.insert(nineX, NineXExample.resource("order-stream-v1.json")) {
            it.append("_id", "oid-tenant-stream").append("aggregateId", "oid-order").append("tenantId", objectId)
                .append("commandId", "c-oid").append("requestId", "r-oid").append("createTime", now)
        }
        run("import").assert().describedAs("$output").isEqualTo(MigrateData.FAILED)
        output.toString().assert().contains("oid-tenant-stream", "tenantId $objectId (ObjectId)")
    }

    private companion object {
        const val PARTITIONS = 4
        const val NEW_CART = "new-cart-of-9x"
    }
}
