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

package me.ahoo.wow.clickhouse.sink

import com.clickhouse.client.api.Client
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.clickhouse.sink.SinkFixtures.ORDER
import me.ahoo.wow.clickhouse.sink.SinkFixtures.recordOf
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.math.BigDecimal
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end ClickHouse verification of R7 access-walk synchronization: re-stamping an aggregate's access attributes
 * via [ClickHouseSink] without a new domain event immediately updates `<ctx>__<agg>__state FINAL` and `_state_flat`
 * (including `MATERIALIZED` `access_<attr>` columns), survives `OPTIMIZE TABLE FINAL`, handles rapid `A -> B -> A`
 * oscillations without hitting deduplication drops, stays idempotent on retries, and never overwrites a newer commit.
 */
class ClickHouseAccessWalkIntegrationTest {
    private val database = "wow_access_walk_${databases.incrementAndGet()}"

    init {
        execute("CREATE DATABASE IF NOT EXISTS $database")
    }

    private fun manifest(vararg attributes: AccessAttributeManifest): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = ORDER.context,
                aggregates = listOf(
                    AggregateManifest(
                        ORDER.name,
                        state = StateManifest("#/\$defs/OrderState"),
                        access = attributes.toList(),
                    ),
                ),
            ),
        ),
        defs = mapOf("OrderState" to SinkFixtures.ORDER_STATE_SCHEMA),
    )

    private fun sinks(
        manifest: Manifest = manifest(AccessAttributeManifest("department", AccessAttributeManifest.Type.STRING)),
        options: ClickHouseSinkOptions = ClickHouseSinkOptions(database = database),
    ) = ClickHouseSinks(ClientStatements(client), manifest, options)

    @Test
    fun `access walk re-stamping immediately updates _state FINAL, materialized access columns, and _state_flat without touching history`(): Unit =
        runTest {
            val sink = sinks().sinkOf("shop", "order")
            val salesAccess = mapOf("owner" to "owner-1", "space" to null, "department" to "sales")
            val legalAccess = mapOf("owner" to "owner-1", "space" to null, "department" to "legal")
            sink.write(
                listOf(
                    recordOf(
                        id = "order-1",
                        version = 1,
                        state = SinkFixtures.stateOf(1, total = "42.50"),
                        access = salesAccess,
                    ),
                    recordOf(
                        id = "order-2",
                        version = 1,
                        state = SinkFixtures.stateOf(1, total = "19.95"),
                        access = salesAccess,
                    ),
                ),
            )
            count("shop__order__state_events").assert().isEqualTo(2)
            count("shop__order__events").assert().isEqualTo(4)
            countWhere("shop__order__state FINAL", "access_department = 'sales'").assert().isEqualTo(2)

            // Simulate an accessRevision walk re-stamping order-1 from sales -> legal (no new domain event!).
            val stamped = sink.stampAll(
                listOf(
                    AccessStamp(
                        ORDER.ref("tenant-1", "order-1"),
                        legalAccess,
                        asOf = 1,
                        epoch = 1,
                        from = 1,
                        until = 2
                    ),
                ),
            )
            stamped.assert().isEqualTo(1)

            // Immediate R7 revocation visibility on _state FINAL and _state_flat.
            countWhere("shop__order__state FINAL", "access_department = 'sales'").assert().isEqualTo(1)
            countWhere("shop__order__state FINAL", "access_department = 'legal'").assert().isEqualTo(1)

            val flat = row("SELECT * FROM $database.shop__order__state_flat WHERE aggregate_id = 'order-1'")
            flat.getString("access").assert().isEqualTo(AccessValues.text(legalAccess))
            flat.getLong("version").assert().isEqualTo(1)
            flat.getBigDecimal("total").assert().isEqualByComparingTo(BigDecimal("42.50"))
            flat.getString("owner_id").assert().isEqualTo("owner-1")
            flat.getString("status").assert().isEqualTo("CREATED")

            // History tables must remain untouched.
            count("shop__order__state_events").assert().isEqualTo(2)
            count("shop__order__events").assert().isEqualTo(4)

            // Survives background/forced ReplacingMergeTree merge.
            execute("OPTIMIZE TABLE $database.shop__order__state FINAL")
            val afterMerge = row(
                "SELECT access, access_department, version, state FROM $database.shop__order__state FINAL " +
                    "WHERE aggregate_id = 'order-1'",
            )
            afterMerge.getString("access_department").assert().isEqualTo("legal")
            afterMerge.getString("access").assert().isEqualTo(AccessValues.text(legalAccess))
            afterMerge.getLong("version").assert().isEqualTo(1)
            afterMerge.getString("state").assert().isEqualTo(SinkFixtures.stateOf(1, total = "42.50"))
        }

    @Test
    fun `oscillations, retry idempotency, and newer commit protection all hold on ReplacingMergeTree`(): Unit = runTest {
        val sink = sinks().sinkOf("shop", "order")
        val ref1 = ORDER.ref("tenant-1", "order-1")
        val ref2 = ORDER.ref("tenant-1", "order-2")
        val sales = mapOf("owner" to "owner-1", "space" to null, "department" to "sales")
        val legal = mapOf("owner" to "owner-1", "space" to null, "department" to "legal")
        val finance = mapOf("owner" to "owner-1", "space" to null, "department" to "finance")

        sink.write(
            listOf(
                recordOf(id = "order-1", version = 1, access = sales),
                recordOf(id = "order-2", version = 1, access = sales),
            ),
        )

        // Rapid oscillation within ClickHouse's deduplication window: sales -> legal -> sales -> legal.
        sink.stamp(AccessStamp(ref1, legal, asOf = 1, epoch = 1, from = 1, until = 2)).assert().isEqualTo(1)
        departmentOf("order-1").assert().isEqualTo("legal")

        // Retry with same (asOf, epoch) and access is idempotent and inserts zero new parts.
        val partsBeforeRetry = activeParts("shop__order__state")
        sink.stamp(AccessStamp(ref1, legal, asOf = 1, epoch = 1, from = 1, until = 2)).assert().isEqualTo(0)
        activeParts("shop__order__state").assert().isEqualTo(partsBeforeRetry)

        sink.stamp(AccessStamp(ref1, sales, asOf = 1, epoch = 2, from = 1, until = 2)).assert().isEqualTo(1)
        departmentOf("order-1").assert().isEqualTo("sales")

        sink.stamp(AccessStamp(ref1, legal, asOf = 1, epoch = 3, from = 1, until = 2)).assert().isEqualTo(1)
        departmentOf("order-1").assert().isEqualTo("legal")

        execute("OPTIMIZE TABLE $database.shop__order__state FINAL")
        departmentOf("order-1").assert().isEqualTo("legal")

        // A newer commit (version = 2) must never be downgraded by an older walk stamp (asOf = 1).
        sink.write(listOf(recordOf(id = "order-2", version = 2, access = finance)))
        sink.stampAll(
            listOf(
                AccessStamp(ref1, sales, asOf = 1, epoch = 4, from = 1, until = 2),
                AccessStamp(ref2, sales, asOf = 1, epoch = 4, from = 1, until = 2),
            ),
        ).assert().isEqualTo(1)
        departmentOf("order-1").assert().isEqualTo("sales")
        departmentOf("order-2").assert().isEqualTo("finance")
    }

    /**
     * #9825: what `_state` keeps of one commit's rows is the attributes of the highest `(access_as_of,
     * access_as_of_epoch)` pair, whatever order inserts arrive in: a stamp of an earlier version or an earlier claim
     * epoch, prepared before a later one and inserted after it, and the commit's own row (`epoch = 0`), read before
     * the stamp and inserted after it.
     */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `rows of one commit that arrive late never replace newer access attributes`(history: Boolean): Unit = runTest {
        val options = ClickHouseSinkOptions(
            database = database,
            aggregates = mapOf(ORDER to AggregateSinkOptions(history = history)),
        )
        val sink = sinks(options = options).sinkOf("shop", "order")
        val ref = ORDER.ref("tenant-1", "order-1")
        val sales = mapOf("owner" to "owner-1", "space" to null, "department" to "sales")
        val us = mapOf("owner" to "owner-1", "space" to null, "department" to "us")
        val eu = mapOf("owner" to "owner-1", "space" to null, "department" to "eu")
        val record = recordOf(id = "order-1", version = 3, access = sales)
        sink.write(listOf(record))
        val table = "`$database`.`shop__order__state`"
        val statements = ClientStatements(client)
        val read = statements.stateRows(database, "shop__order__state", listOf(ref))
        val slowEarlierVersion =
            ClickHouseAccessStamps.prepareUpdates(ORDER, read, listOf(AccessStamp(ref, us, 7, 5, 1, 8))).single()
        val slowEarlierEpoch =
            ClickHouseAccessStamps.prepareUpdates(ORDER, read, listOf(AccessStamp(ref, us, 9, 1, 1, 10))).single()

        sink.stamp(AccessStamp(ref, eu, asOf = 9, epoch = 2, from = 1, until = 10)).assert().isEqualTo(1)
        statements.insert(table, "slow-stamp-earlier-version") { it.write(slowEarlierVersion.bytes) }
        statements.insert(table, "slow-stamp-earlier-epoch") { it.write(slowEarlierEpoch.bytes) }
        departmentOf("order-1").assert().isEqualTo("eu")

        // The commit's own row lands again in another batch, so its insert's token is another one.
        sink.write(listOf(record, recordOf(id = "order-2", version = 1, access = sales)))
        departmentOf("order-1").assert().isEqualTo("eu")
        execute("OPTIMIZE TABLE $database.shop__order__state FINAL")
        departmentOf("order-1").assert().isEqualTo("eu")

        // Stamped as of the commit's own version (epoch = 1), it still wins over the commit's own row (epoch = 0).
        val ref3 = ORDER.ref("tenant-1", "order-3")
        val newest = recordOf(id = "order-3", version = 2, access = sales)
        sink.write(listOf(newest))
        sink.stamp(AccessStamp(ref3, eu, asOf = 2, epoch = 1, from = 1, until = 3)).assert().isEqualTo(1)
        sink.write(listOf(newest, recordOf(id = "order-4", version = 1, access = sales)))
        departmentOf("order-3").assert().isEqualTo("eu")
        // A newer commit's row always does.
        sink.write(listOf(recordOf(id = "order-3", version = 3, access = us)))
        departmentOf("order-3").assert().isEqualTo("us")
        // Large asOf delta (> 32767) and Int.MAX_VALUE stay exact in UInt128 without saturation.
        sink.stamp(AccessStamp(ref3, us, asOf = 40_000, epoch = 2, from = 1, until = 40_001)).assert().isEqualTo(1)
        sink.stamp(AccessStamp(ref3, eu, asOf = 40_001, epoch = 0, from = 1, until = 40_002)).assert().isEqualTo(1)
        departmentOf("order-3").assert().isEqualTo("eu")
        sink.stamp(AccessStamp(ref3, us, asOf = Int.MAX_VALUE, epoch = 1, from = 1, until = Int.MAX_VALUE))
            .assert().isEqualTo(1)
        departmentOf("order-3").assert().isEqualTo("us")
        sink.write(listOf(recordOf(id = "order-3", version = 4, access = sales)))
        departmentOf("order-3").assert().isEqualTo("sales")
        sink.write(listOf(recordOf(id = "order-3", version = Int.MAX_VALUE, access = eu)))
        departmentOf("order-3").assert().isEqualTo("eu")
    }

    @Test
    fun `declared access attribute named epoch coexists cleanly with access_as_of_epoch`(): Unit = runTest {
        val sink = sinks(
            manifest(AccessAttributeManifest("epoch", AccessAttributeManifest.Type.STRING)),
        ).sinkOf("shop", "order")
        val ref = ORDER.ref("tenant-1", "order-epoch")
        sink.write(
            listOf(
                recordOf(
                    id = "order-epoch",
                    version = 1,
                    access = mapOf("owner" to "owner-1", "space" to null, "epoch" to "v1"),
                ),
            ),
        )
        sink.stamp(
            AccessStamp(
                ref,
                mapOf("owner" to "owner-1", "space" to null, "epoch" to "v2"),
                asOf = 1,
                epoch = 2,
                from = 1,
                until = 2
            ),
        ).assert().isEqualTo(1)

        val current = row(
            "SELECT access_as_of_epoch, access_epoch FROM $database.shop__order__state FINAL " +
                "WHERE aggregate_id = 'order-epoch'",
        )
        current.getLong("access_as_of_epoch").assert().isEqualTo(2L)
        current.getString("access_epoch").assert().isEqualTo("v2")
    }

    @Test
    fun `history false and newly declared access attribute columns are populated on stampAll`(): Unit = runTest {
        val options = ClickHouseSinkOptions(
            database = database,
            aggregates = mapOf(ORDER to AggregateSinkOptions(history = false)),
        )
        val initial = sinks(
            manifest(AccessAttributeManifest("department", AccessAttributeManifest.Type.STRING)),
            options,
        ).sinkOf("shop", "order")
        initial.write(
            listOf(
                recordOf(
                    id = "order-1",
                    version = 1,
                    access = mapOf("owner" to "owner-1", "space" to null, "department" to "sales"),
                ),
            ),
        )

        // Upgrade adds a new @Access attribute "region", triggering an access walk before any new command arrives.
        val upgraded = sinks(
            manifest(
                AccessAttributeManifest("department", AccessAttributeManifest.Type.STRING),
                AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING),
            ),
            options,
        ).sinkOf("shop", "order")
        val updatedAccess = mapOf(
            "owner" to "owner-1",
            "space" to null,
            "department" to "legal",
            "region" to "apac",
        )
        upgraded.stamp(
            AccessStamp(ORDER.ref("tenant-1", "order-1"), updatedAccess, asOf = 1, epoch = 1, from = 1, until = 2)
        )
            .assert().isEqualTo(1)

        val current = row(
            "SELECT access_department, access_region FROM $database.shop__order__state FINAL " +
                "WHERE aggregate_id = 'order-1'",
        )
        current.getString("access_department").assert().isEqualTo("legal")
        current.getString("access_region").assert().isEqualTo("apac")
        // Empty ref lookup returns empty list without querying ClickHouse.
        ClientStatements(client).stateRows(database, "shop__order__state", emptyList()).assert().isEmpty()
    }

    private fun departmentOf(id: String): String = row(
        "SELECT access_department FROM $database.shop__order__state FINAL WHERE aggregate_id = '$id'",
    ).getString("access_department")

    private fun activeParts(table: String): Long = row(
        "SELECT count() AS n FROM system.parts WHERE database = '$database' AND table = '$table' AND active = 1",
    ).getLong("n")

    private fun count(target: String): Long = row("SELECT count() AS n FROM $database.$target").getLong("n")

    private fun countWhere(target: String, predicate: String): Long =
        row("SELECT count() AS n FROM $database.$target WHERE $predicate").getLong("n")

    private fun row(sql: String) = client.queryAll(sql).single()

    private fun execute(sql: String) {
        client.execute(sql).get(30, TimeUnit.SECONDS).close()
    }

    private companion object {
        val databases = AtomicInteger()

        val client: Client by lazy {
            val container = WowContainers.clickHouse
            Client.Builder()
                .addEndpoint(container.httpUrl)
                .setUsername(container.username)
                .setPassword(container.password)
                .build()
        }
    }
}
