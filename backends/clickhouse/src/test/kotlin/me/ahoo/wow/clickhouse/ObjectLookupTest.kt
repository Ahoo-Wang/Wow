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

package me.ahoo.wow.clickhouse

import com.clickhouse.client.api.ServerException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkSchema
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Verifies every row of the [ObjectLookup] truth table and [ClickHouseSinkSchema.backingStateOf]. */
class ObjectLookupTest {
    @Test
    fun `existsTableSql quotes database and table and decodeExists validates JSONEachRow results`() {
        ClickHouseMetadata.existsTableSql("shop`db", "wow_catalog")
            .assert().isEqualTo("""EXISTS TABLE `shop\`db`.`wow_catalog`""")
        ClickHouseMetadata.decodeExists(listOf(WowJson.mapper.readTree("""{"result":0}"""))).assert().isFalse()
        ClickHouseMetadata.decodeExists(listOf(WowJson.mapper.readTree("""{"result":1}"""))).assert().isTrue()

        assertThrows<IllegalStateException> { ClickHouseMetadata.decodeExists(emptyList()) }
        assertThrows<IllegalStateException> {
            ClickHouseMetadata.decodeExists(
                listOf(
                    WowJson.mapper.readTree("""{"result":1}"""),
                    WowJson.mapper.readTree("""{"result":1}"""),
                ),
            )
        }
        assertThrows<IllegalStateException> {
            ClickHouseMetadata.decodeExists(listOf(WowJson.mapper.readTree("""{"other":1}""")))
        }
        assertThrows<IllegalStateException> {
            ClickHouseMetadata.decodeExists(listOf(WowJson.mapper.readTree("""{"result":"1"}""")))
        }
        assertThrows<IllegalStateException> {
            ClickHouseMetadata.decodeExists(listOf(WowJson.mapper.readTree("""{"result":2}""")))
        }
    }

    @Test
    fun `lookup implements the five-row truth table for system tables and EXISTS TABLE`(): Unit = runTest {
        // Row 1: system.tables returns a row -> Present, EXISTS not called.
        var existsCalls = 0
        ClickHouseMetadata.lookup(
            read = { "ReplacingMergeTree" },
            exists = {
                existsCalls++
                true
            },
        ).assert().isEqualTo(ObjectLookup.Present("ReplacingMergeTree"))
        existsCalls.assert().isEqualTo(0)

        // Row 2a: system.tables empty + EXISTS 0 -> Absent.
        ClickHouseMetadata.lookup<String>(read = { null }, exists = { false })
            .assert().isEqualTo(ObjectLookup.Absent)

        // Row 2b: system.tables empty + EXISTS UNKNOWN_DATABASE (81) -> Absent.
        ClickHouseMetadata.lookup<String>(
            read = { null },
            exists = { throw ServerException(ClickHouseFailures.UNKNOWN_DATABASE_CODE, "Unknown db", 404, "q1") },
        ).assert().isEqualTo(ObjectLookup.Absent)

        // Row 3: system.tables empty + EXISTS ACCESS_DENIED (497) -> Hidden.
        ClickHouseMetadata.lookup<String>(
            read = { null },
            exists = { throw ServerException(ClickHouseFailures.ACCESS_DENIED_CODE, "Access denied", 403, "q2") },
        ).assert().isEqualTo(ObjectLookup.Hidden)

        // Row 4a: system.tables empty + EXISTS 1 + re-read finds row -> Present.
        var readCalls = 0
        ClickHouseMetadata.lookup(
            read = { if (++readCalls == 1) null else "ReplacingMergeTree" },
            exists = { true },
        ).assert().isEqualTo(ObjectLookup.Present("ReplacingMergeTree"))
        readCalls.assert().isEqualTo(2)

        // Row 4b: system.tables empty + EXISTS 1 + re-read still empty -> Hidden.
        readCalls = 0
        ClickHouseMetadata.lookup<String>(
            read = {
                readCalls++
                null
            },
            exists = { true },
        ).assert().isEqualTo(ObjectLookup.Hidden)
        readCalls.assert().isEqualTo(2)

        // Row 5: other server errors and CancellationException are rethrown.
        assertThrows<ServerException> {
            ClickHouseMetadata.lookup<String>(
                read = { null },
                exists = { throw ServerException(202, "Busy", 503, "q3") },
            )
        }
        assertThrows<CancellationException> {
            ClickHouseMetadata.lookup<String>(
                read = { null },
                exists = { throw CancellationException("cancelled") },
            )
        }
        assertThrows<IllegalStateException> {
            ClickHouseMetadata.lookup<String>(
                read = { throw IllegalStateException("read failed") },
                exists = { true },
            )
        }
    }

    @Test
    fun `resolveLocalLookup preserves Present, Absent, and Hidden for Distributed tables`(): Unit = runTest {
        val engineFull = "Distributed('default', currentDatabase(), 'state_local', sipHash64(tenant_id))"
        val meta = ClickHouseMetadata.LocalTableMeta("ReplacingMergeTree", "tenant_id")

        ClickHouseMetadata.resolveLocalLookup("shop", "MergeTree", "MergeTree()") { _, _ ->
            error("non-Distributed should not invoke lookup")
        }.assert().isNull()

        ClickHouseMetadata.resolveLocalLookup("shop", "Distributed", engineFull) { db, table ->
            db.assert().isEqualTo("shop")
            table.assert().isEqualTo("state_local")
            ObjectLookup.Present(meta)
        }.assert().isEqualTo(ClickHouseMetadata.LocalTargetLookup("shop", "state_local", ObjectLookup.Present(meta)))

        ClickHouseMetadata.resolveLocalLookup("shop", "Distributed", engineFull) { _, _ -> ObjectLookup.Hidden }
            .assert().isEqualTo(ClickHouseMetadata.LocalTargetLookup("shop", "state_local", ObjectLookup.Hidden))

        ClickHouseMetadata.resolveLocalLookup("shop", "Distributed", engineFull) { _, _ -> ObjectLookup.Absent }
            .assert().isEqualTo(ClickHouseMetadata.LocalTargetLookup("shop", "state_local", ObjectLookup.Absent))
    }

    @Test
    fun `backingStateOf derives _state only from valid _state_flat names`() {
        ClickHouseSinkSchema.backingStateOf("shop__order__state_flat").assert().isEqualTo("shop__order__state")
        ClickHouseSinkSchema.backingStateOf("shop__order__state").assert().isNull()
        ClickHouseSinkSchema.backingStateOf("orders").assert().isNull()
        ClickHouseSinkSchema.backingStateOf("__state_flat").assert().isNull()
    }
}
