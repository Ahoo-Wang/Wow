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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.log.EventRecord
import org.junit.jupiter.api.Test

internal class MigrateDataExportTest : MigrateDataFixtures() {
    @Test
    fun `export writes back what V10 wrote after the cut-over, and refuses a V10-only type`(): Unit = runBlocking {
        val config = config().toString()
        run("import", "--config", config).assert().isEqualTo(MigrateData.OK)
        val last = StreamConverter(NineXExample.plan).convert(NineXExample.stream("order-stream-v4.json"))
        log.append(
            last.copyWith(
                version = 5,
                commandId = "v10-receive",
                requestId = "v10-receive",
                events = listOf(EventRecord("example.order.OrderReceived", 1, "{}")),
            ),
        )
        run("export", "--config", config, "--dry-run").assert().isEqualTo(MigrateData.OK)
        printed.assert().contains("Dry run done: 1 streams would be exported; nothing was written.")
        exportTarget.written.assert().isEmpty()

        run("export", "--config", config).assert().isEqualTo(MigrateData.OK)
        printed.assert().contains("example done: 1 streams exported to 9.x, 8 already there")
            .contains("EQUAL example-service.order <- example.order: V10 5 streams, 9.x 5 streams")
            .contains("Export done: 9.x holds every stream V10 holds; start 9.x again.")
        FileCheckpointRepository(directory.resolve("migrate-data.checkpoint.json")).load()
            .exportOf(NineXExample.CONTEXT)!!.exported.assert().isEqualTo(1)

        source.add(
            NineXExample.stream("cart-stream-v1.json").let {
                it.copy(id = "9x-only", aggregateId = it.aggregateId.copy(id = "9x-cart"))
            }
        )
        run("export", "--config", config).assert().isEqualTo(MigrateData.DIFFERS)
        printed.assert().contains("DIFFERS example-service.cart").contains("hold different numbers of streams")

        log.append(
            last.copyWith(
                version = 6,
                commandId = "v10-v2",
                requestId = "v10-v2",
                events = listOf(EventRecord("example.order.OrderCreated", 2, "{}")),
            ),
        )
        run("export", "--config", config).assert().isEqualTo(MigrateData.FAILED)
        printed.assert().contains("REFUSED the V10 event example.order.OrderCreated@2").contains("Export refused")
        exportTarget.written.size.assert().isEqualTo(1)
        run("export", "--config", config, "--snapshots").assert().isEqualTo(MigrateData.USAGE_ERROR)
    }

    /** Runs the export of [config], dry and then for real: each fails for good, printing [says], and writes nothing. */
    private suspend fun refused(config: String, vararg says: String) {
        listOf(arrayOf("--dry-run"), emptyArray<String>()).forEach { options ->
            output.reset()
            run("export", "--config", config, *options).assert().describedAs(printed).isEqualTo(MigrateData.FAILED)
            printed.assert().contains(
                *says
            ).contains("Export refused").doesNotContain("Dry run done", "streams exported to 9.x")
            exportTarget.written.assert().isEmpty()
            FileCheckpointRepository(directory.resolve("migrate-data.checkpoint.json")).load()
                .exportOf(NineXExample.CONTEXT).assert().isNull()
        }
    }

    @Test
    fun `an event with a field of a renamed 9x field's name refuses the export, dry or not`(): Unit = runBlocking {
        val renaming = NineXExample.MAP_TEXT.replace(
            "{ \"from\": \"order_paid\", \"to\": \"OrderPaid\" }",
            "{ \"from\": \"order_paid\", \"to\": \"OrderPaid\", \"fields\": { \"oldAmount\": \"amount\" } }",
        )
        renaming.assert().contains("oldAmount")
        val config = config(renaming).toString()
        run("import", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        val paid = EventRecord("example.order.OrderPaid", 1, """{"amount":100,"oldAmount":"private-text"}""")
        log.append(
            StreamConverter(NineXExample.plan).convert(NineXExample.stream("order-stream-v4.json")).copyWith(
                version = 5,
                commandId = "v10-pay",
                requestId = "v10-pay",
                events = listOf(paid),
            ),
        )
        refused(
            config,
            "REFUSED the V10 event example.order.OrderPaid@1 of example.order holds the field oldAmount, but 9.x's " +
                "oldAmount is its field amount in the map (1 streams",
            "VERDICT example: no rollback by export: the window closed at",
        )
        printed.assert().doesNotContain("private-text")
    }

    @Test
    fun `an id V10 gave an instance in each of two tenants refuses the export, dry or not`(): Unit = runBlocking {
        val config = config().toString()
        run("import", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        val first = StreamConverter(NineXExample.plan).convert(NineXExample.stream("cart-stream-v1.json"))
        listOf("tenant-a", "tenant-b").forEach { tenant ->
            val ref = first.ref.type.ref(tenant, "shared-cart")
            log.append(first.copyWith(ref = ref, commandId = tenant, requestId = tenant))
        }
        refused(
            config,
            "CONFLICT example.cart/tenant-",
            "/shared-cart v1 are both V10's",
            "CONFLICT 2 streams in all",
            "VERDICT example: no rollback by export: 9.x keeps one instance of an aggregate name and id",
        )
    }

    @Test
    fun `an id the map excludes, whose first stream 9x lacks, refuses the export of every stream, dry or not`(): Unit = runBlocking {
        val second = NineXExample.stream("order-stream-v2.json")
        source.add(second.copy(id = "headless", aggregateId = second.aggregateId.copy(id = "headless-order")))
        val config = config(excluding("headless-order")).toString()
        run("import", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        val held = source.collection("order").size
        val converter = StreamConverter(NineXExample.plan)
        // One V10 made at the excluded id, then one that could go back by itself.
        val first = converter.convert(NineXExample.stream("order-stream-v1.json"))
        val created = first.copyWith(
            ref = first.ref.type.ref(first.ref.tenantId, "headless-order"),
            commandId = "v10-create",
            requestId = "v10-create",
        )
        val received = converter.convert(NineXExample.stream("order-stream-v4.json")).copyWith(
            version = 5,
            commandId = "v10-receive",
            requestId = "v10-receive",
            events = listOf(EventRecord("example.order.OrderReceived", 1, "{}")),
        )
        listOf(created, received).forEach { log.append(it) }
        refused(
            config,
            "example: 10 streams up to the heads, 1 not in 9.x",
            "CONFLICT example.order/(0)/headless-order v1 is excluded by the map and cannot be exported to 9.x",
            "VERDICT example: no rollback by export: 9.x keeps one instance of an aggregate name and id",
        )
        source.collection("order").size.assert().isEqualTo(held)
    }

    @Test
    fun `a dry-run export reads the checkpoints kept in the target, and takes no lease`(): Unit = runBlocking {
        val config = config(checkpoint = "target:example").toString()
        run("import", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        val before = checkpointTable.load("example")!!
        run("export", "--config", config, "--dry-run").assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printed.assert().contains("Dry run done")
        checkpointTable.load("example").assert().isEqualTo(before)
        // The export role was never taken: its first acquisition is at epoch 1.
        leaseStore.acquire(
            TargetCheckpointLeases.groupOf("example"),
            CheckpointRole.EXPORT.partition,
            "probe",
            TargetCheckpointLeases.TTL
        )!!
            .epoch.assert().isEqualTo(1)
    }
}
