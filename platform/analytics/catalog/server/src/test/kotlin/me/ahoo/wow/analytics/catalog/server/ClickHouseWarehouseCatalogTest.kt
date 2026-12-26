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

package me.ahoo.wow.analytics.catalog.server

import com.clickhouse.client.api.Client
import com.clickhouse.client.api.query.QueryResponse
import com.clickhouse.client.api.query.QuerySettings
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourcePathType
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableName
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.CompletableFuture

/** Source table discovery and lookup SQL filtering in [ClickHouseWarehouseCatalog]. */
class ClickHouseWarehouseCatalogTest {
    private fun responseOf(body: String): CompletableFuture<QueryResponse> {
        val response = mockk<QueryResponse>(relaxed = true)
        every { response.inputStream } returns ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
        return CompletableFuture.completedFuture(response)
    }

    private suspend fun ClickHouseWarehouseCatalog.okSnapshot(database: String) =
        watchSnapshot().getValue(database).also { it.failure.assert().isNull() }

    @Test
    fun `watchSnapshot and table queries exclude all dot-prefixed internal tables`(): Unit = runBlocking {
        val queries = mutableListOf<String>()
        val client = mockk<Client>()
        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
            val sql = firstArg<String>()
            val params = secondArg<Map<String, Any>>()
            queries += sql
            when {
                "LEFT JOIN" in sql -> responseOf(
                    """{"database":"wow_finance","name":"orders","uuid":"u-orders","engine":"MergeTree",""" +
                        """"engine_full":"","comment":"","sorting_key":"",""" +
                        """"modified":"2026-01-01 00:00:00","columns":"123"}""" + "\n",
                )
                "EXISTS TABLE" in sql -> responseOf("""{"result":0}""" + "\n")
                "FROM system.tables" in sql -> {
                    val table = params["table"].toString()
                    if (table.startsWith(".")) {
                        responseOf("")
                    } else {
                        responseOf("""{"uuid":"u-orders","engine":"MergeTree"}""" + "\n")
                    }
                }
                "FROM system.columns" in sql -> responseOf("""{"name":"id","type":"String"}""" + "\n")
                else -> error("Unexpected SQL: $sql")
            }
        }
        val catalog = ClickHouseWarehouseCatalog(client, "ch", listOf("wow_finance"))

        val listed = catalog.okSnapshot("wow_finance").tables
        listed.map { it.name }.assert().containsExactly("orders")
        val watchSql = queries.first { "LEFT JOIN" in it }
        watchSql.assert().contains("NOT startsWith(name, '.')")
        watchSql.assert().doesNotContain("'.inner'")

        val hidden = catalog.table("wow_finance", ".tmp.inner_id.365a65c4-1a79-4224-bf9c-000000000000")
        hidden.assert().isNull()
        queries.last().assert().contains("NOT startsWith(name, '.')")
        queries.last().assert().doesNotContain("'.inner'")

        val visible = checkNotNull(catalog.table("wow_finance", "orders"))
        visible.name.assert().isEqualTo("orders")
        visible.columns.assert().containsExactly(SourceColumn("id", "String"))
        val tableLookupSql = queries[queries.size - 2]
        tableLookupSql.assert().contains("NOT startsWith(name, '.')")
        tableLookupSql.assert().doesNotContain("'.inner'")
    }

    @Test
    fun `the tables a Distributed definition links should be followed within the catalog's databases`(): Unit = runBlocking {
        val watchRows = listOf(
            watchRow("a", "wow_catalog", "ReplacingMergeTree"),
            watchRow("a", "part", "MergeTree", sortingKey = "id"),
            watchRow("a", "whole", "Distributed", "Distributed('c', 'a', 'part')"),
            watchRow("a", "empty_db", "Distributed", "Distributed('c', '', 'part')"),
            watchRow("a", "braced", "Distributed", "Distributed('c', 'a', 'part{1}')"),
            watchRow("a", "far", "Distributed", "Distributed('c', 'outside', 'part')"),
            watchRow("a", "odd", "Distributed", "Distributed('c', concat('a', 'b'), 'part')"),
            watchRow("b", "whole", "Distributed", "Distributed('c', 'a', 'part')"),
        ).joinToString("\n")
        val client = mockk<Client>()
        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
            val sql = firstArg<String>()
            when {
                "LEFT JOIN" in sql -> responseOf("$watchRows\n")
                "EXISTS TABLE" in sql -> responseOf("""{"result":0}""" + "\n")
                "SELECT engine, sorting_key FROM system.tables" in sql -> responseOf("")
                "engine = 'Distributed'" in sql -> responseOf(
                    listOf(
                        spread("a", "whole", "Distributed('c', 'a', 'part')"),
                        spread("a", "empty_db", "Distributed('c', '', 'part')"),
                        spread("a", "braced", "Distributed('c', 'a', 'part{1}')"),
                        spread("a", "far", "Distributed('c', 'outside', 'part')"),
                        spread("a", "odd", "Distributed('c', concat('a', 'b'), 'part')"),
                        spread("b", "whole", "Distributed('c', 'a', 'part')"),
                    ).joinToString("\n"),
                )
                "GROUP BY `table`" in sql -> responseOf("""{"table":"part","written_at":"t1","rows":"7"}""")
                else -> error("Unexpected SQL: $sql")
            }
        }
        val catalog = ClickHouseWarehouseCatalog(client, "ch", listOf("a", "b"))

        catalog.sameRows("a", "part").assert()
            .containsExactlyInAnyOrder(
                WarehouseTableName("a", "whole"),
                WarehouseTableName("a", "empty_db"),
                WarehouseTableName("b", "whole"),
            )
        catalog.sameRows("a", "part{1}").assert().containsExactly(WarehouseTableName("a", "braced"))
        catalog.sameRows("b", "whole").assert()
            .containsExactlyInAnyOrder(
                WarehouseTableName("a", "part"),
                WarehouseTableName("a", "whole"),
                WarehouseTableName("a", "empty_db"),
            )
        // One over a table the catalog does not read, and one whose definition it cannot read, are linked to none.
        catalog.sameRows("a", "far").assert().isEmpty()
        catalog.sameRows("a", "odd").assert().isEmpty()
        val snapshots = catalog.watchSnapshot()
        snapshots.getValue("a").failure.assert().isNull()
        snapshots.getValue("a").changes.assert().isEqualTo(
            mapOf("part" to "t1|7", "whole" to "part=t1|7", "empty_db" to "part=t1|7"),
        )
        snapshots.getValue("b").failure.assert().isNull()
        snapshots.getValue("b").changes.assert().isEqualTo(
            mapOf("whole" to "a.part=t1|7"),
        )
    }

    @Test
    fun `Distributed tables should be classified by local engine and sorting-key sharding alignment`(): Unit =
        runBlocking {
            val client = mockk<Client>()
            every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
                val sql = firstArg<String>()
                val params = secondArg<Map<String, Any>>()
                when {
                    "FROM system.columns" in sql -> responseOf("""{"name":"tenant_id","type":"String"}""" + "\n")
                    "SELECT engine, sorting_key FROM system.tables" in sql -> when (params["table"]) {
                        "state_local" -> responseOf(
                            """{"engine":"ReplicatedReplacingMergeTree","sorting_key":"tenant_id, aggregate_id"}""" + "\n",
                        )
                        "plain_local" -> responseOf(
                            """{"engine":"ReplicatedMergeTree","sorting_key":"tenant_id, aggregate_id"}""" + "\n",
                        )
                        else -> responseOf("")
                    }
                    "FROM system.tables" in sql -> when (params["table"]) {
                        "aligned" -> responseOf(
                            """{"uuid":"u1","engine":"Distributed","engine_full":"Distributed('c', 'db', 'state_local', sipHash64(tenant_id, aggregate_id))"}""" + "\n",
                        )
                        "misaligned" -> responseOf(
                            """{"uuid":"u2","engine":"Distributed","engine_full":"Distributed('c', 'db', 'state_local', sipHash64(id))"}""" + "\n",
                        )
                        "plain_dist" -> responseOf(
                            """{"uuid":"u3","engine":"Distributed","engine_full":"Distributed('c', 'db', 'plain_local', rand())"}""" + "\n",
                        )
                        "missing_local" -> responseOf(
                            """{"uuid":"u4","engine":"Distributed","engine_full":"Distributed('c', 'db', 'gone_local', sipHash64(tenant_id, aggregate_id))"}""" + "\n",
                        )
                        else -> responseOf("")
                    }
                    else -> error("Unexpected SQL: $sql")
                }
            }
            val catalog = ClickHouseWarehouseCatalog(client, "ch", listOf("db"))

            val aligned = checkNotNull(catalog.table("db", "aligned"))
            aligned.readMode.assert().isEqualTo(TableReadMode.FINAL)
            aligned.readProblem.assert().isNull()

            val misaligned = checkNotNull(catalog.table("db", "misaligned"))
            misaligned.readMode.assert().isEqualTo(TableReadMode.UNSUPPORTED)
            misaligned.readProblem.assert().contains("sipHash64(id)", "outside the local sorting key")

            val plain = checkNotNull(catalog.table("db", "plain_dist"))
            plain.readMode.assert().isEqualTo(TableReadMode.DIRECT)
            plain.readProblem.assert().isNull()

            val missingLocal = checkNotNull(catalog.table("db", "missing_local"))
            missingLocal.readMode.assert().isEqualTo(TableReadMode.UNSUPPORTED)
            missingLocal.readProblem.assert().contains("local table cannot be inspected")
        }

    @Test
    fun `state_flat views inherit UNSUPPORTED read mode from their backing _state table`(): Unit = runBlocking {
        val catalog = ClickHouseWarehouseCatalog(stateFlatClient(), "ch", listOf("db"))

        val listed = catalog.okSnapshot("db").tables.associateBy { it.name }
        listed.getValue("shop__bad__state_flat").readState.assert()
            .contains("UNSUPPORTED", "shop__bad__state", "rand()")
        listed.getValue("shop__good__state_flat").readState.assert().isEqualTo("DIRECT")

        val badFlat = checkNotNull(catalog.table("db", "shop__bad__state_flat"))
        badFlat.readMode.assert().isEqualTo(TableReadMode.UNSUPPORTED)
        badFlat.readProblem.assert().contains("shop__bad__state", "rand()")

        val goodFlat = checkNotNull(catalog.table("db", "shop__good__state_flat"))
        goodFlat.readMode.assert().isEqualTo(TableReadMode.DIRECT)
        goodFlat.readProblem.assert().isNull()
    }

    @Test
    fun `state_flat with missing or non-merging backing _state is UNSUPPORTED for sink format and DIRECT for plain views`(): Unit =
        runBlocking {
            val catalog = ClickHouseWarehouseCatalog(stateFlatEdgeClient(), "ch", listOf("db"))

            val sinkMissing = checkNotNull(catalog.table("db", "shop__gone__state_flat"))
            sinkMissing.readMode.assert().isEqualTo(TableReadMode.UNSUPPORTED)
            sinkMissing.readProblem.assert().contains("shop__gone__state", "does not exist")

            val sinkNonMerging = checkNotNull(catalog.table("db", "shop__plain__state_flat"))
            sinkNonMerging.readMode.assert().isEqualTo(TableReadMode.UNSUPPORTED)
            sinkNonMerging.readProblem.assert().contains("shop__plain__state", "MergeTree")

            val userMissing = checkNotNull(catalog.table("db", "user__gone__state_flat"))
            userMissing.readMode.assert().isEqualTo(TableReadMode.DIRECT)
            userMissing.readProblem.assert().isNull()

            val userNonMerging = checkNotNull(catalog.table("db", "user__plain__state_flat"))
            userNonMerging.readMode.assert().isEqualTo(TableReadMode.DIRECT)
            userNonMerging.readProblem.assert().isNull()
        }

    @Test
    fun `watchSnapshot evaluates Distributed and state_flat readState in one system tables query`(): Unit =
        runBlocking {
            val watchRows = listOf(
                """{"database":"db","name":"shop__good__state_local","uuid":"u0","engine":"ReplicatedReplacingMergeTree","engine_full":"","comment":"wow-sink-format:1","sorting_key":"tenant_id, aggregate_id","modified":"2026-01-01 00:00:00","columns":"0"}""",
                """{"database":"db","name":"shop__good__state","uuid":"u1","engine":"Distributed","engine_full":"Distributed('c', 'db', 'shop__good__state_local', sipHash64(tenant_id, aggregate_id))","comment":"wow-sink-format:1","sorting_key":"","modified":"2026-01-01 00:00:00","columns":"1"}""",
                """{"database":"db","name":"shop__good__state_flat","uuid":"u2","engine":"View","engine_full":"","comment":"wow-sink-format:1","sorting_key":"","modified":"2026-01-01 00:00:00","columns":"2"}""",
                """{"database":"db","name":"shop__bad__state_local","uuid":"u3","engine":"ReplicatedReplacingMergeTree","engine_full":"","comment":"wow-sink-format:1","sorting_key":"tenant_id, aggregate_id","modified":"2026-01-01 00:00:00","columns":"3"}""",
                """{"database":"db","name":"shop__bad__state","uuid":"u4","engine":"Distributed","engine_full":"Distributed('c', 'db', 'shop__bad__state_local', rand())","comment":"wow-sink-format:1","sorting_key":"","modified":"2026-01-01 00:00:00","columns":"4"}""",
                """{"database":"db","name":"shop__bad__state_flat","uuid":"u5","engine":"View","engine_full":"","comment":"wow-sink-format:1","sorting_key":"","modified":"2026-01-01 00:00:00","columns":"5"}""",
            ).joinToString("\n")
            var queryCount = 0
            val client = mockk<Client>()
            every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
                val sql = firstArg<String>()
                when {
                    "FROM system.tables LEFT JOIN" in sql -> {
                        queryCount++
                        responseOf("$watchRows\n")
                    }
                    "EXISTS TABLE" in sql -> responseOf("""{"result":0}""" + "\n")
                    else -> error("Unexpected SQL: $sql")
                }
            }
            val catalog = ClickHouseWarehouseCatalog(client, "ch", listOf("db"))
            val byName = catalog.watchSnapshot().getValue("db").tables.associateBy { it.name }
            queryCount.assert().isEqualTo(1)
            byName.getValue("shop__good__state").readState.assert().isEqualTo("FINAL")
            byName.getValue("shop__good__state_flat").readState.assert().isEqualTo("DIRECT")
            byName.getValue("shop__bad__state").readState.assert().contains("UNSUPPORTED", "rand()")
            byName.getValue("shop__bad__state_flat").readState.assert().contains("UNSUPPORTED", "shop__bad__state")
        }

    private fun stateFlatEdgeClient(): Client {
        val backingRows = mapOf(
            "shop__plain__state" to """{"engine":"MergeTree","engine_full":"MergeTree"}""" + "\n",
            "user__plain__state" to """{"engine":"MergeTree","engine_full":"MergeTree"}""" + "\n",
        )
        val viewRows = mapOf(
            "shop__gone__state_flat" to """{"uuid":"u1","engine":"View","engine_full":"","comment":"wow-sink-format:1"}""" + "\n",
            "shop__plain__state_flat" to """{"uuid":"u2","engine":"View","engine_full":"","comment":"wow-sink-format:1"}""" + "\n",
            "user__gone__state_flat" to """{"uuid":"u3","engine":"View","engine_full":"","comment":""}""" + "\n",
            "user__plain__state_flat" to """{"uuid":"u4","engine":"View","engine_full":"","comment":""}""" + "\n",
        )
        val client = mockk<Client>()
        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
            val sql = firstArg<String>()
            val table = secondArg<Map<String, Any>>()["table"]?.toString()
            when {
                "FROM system.columns" in sql -> responseOf("""{"name":"tenant_id","type":"String"}""" + "\n")
                "EXISTS TABLE" in sql -> responseOf("""{"result":0}""" + "\n")
                "SELECT engine, engine_full, sorting_key FROM system.tables" in sql ->
                    responseOf(backingRows[table].orEmpty())
                "FROM system.tables" in sql -> responseOf(viewRows[table].orEmpty())
                else -> error("Unexpected SQL: $sql")
            }
        }
        return client
    }

    private fun stateFlatClient(): Client {
        val localRows = mapOf(
            "bad_local" to """{"engine":"ReplicatedReplacingMergeTree","sorting_key":"tenant_id, aggregate_id"}""" + "\n",
            "good_local" to """{"engine":"ReplicatedReplacingMergeTree","sorting_key":"tenant_id, aggregate_id"}""" + "\n",
        )
        val backingRows = mapOf(
            "shop__bad__state" to
                """{"engine":"Distributed","engine_full":"Distributed('c', 'db', 'bad_local', rand())"}""" + "\n",
            "shop__good__state" to
                """{"engine":"Distributed","engine_full":"Distributed('c', 'db', 'good_local', sipHash64(tenant_id, aggregate_id))"}""" + "\n",
        )
        val viewRows = mapOf(
            "shop__bad__state_flat" to """{"uuid":"u2","engine":"View","engine_full":"","comment":"wow-sink-format:1"}""" + "\n",
            "shop__good__state_flat" to """{"uuid":"u4","engine":"View","engine_full":"","comment":"wow-sink-format:1"}""" + "\n",
        )
        val listBody = listOf(
            """{"database":"db","name":"shop__bad__state","uuid":"u1","engine":"Distributed","engine_full":"Distributed('c', 'db', 'bad_local', rand())","comment":"wow-sink-format:1","modified":"2026-01-01 00:00:00","columns":"1"}""",
            """{"database":"db","name":"shop__bad__state_flat","uuid":"u2","engine":"View","engine_full":"","comment":"wow-sink-format:1","modified":"2026-01-01 00:00:00","columns":"2"}""",
            """{"database":"db","name":"shop__good__state","uuid":"u3","engine":"Distributed","engine_full":"Distributed('c', 'db', 'good_local', sipHash64(tenant_id, aggregate_id))","comment":"wow-sink-format:1","modified":"2026-01-01 00:00:00","columns":"3"}""",
            """{"database":"db","name":"shop__good__state_flat","uuid":"u4","engine":"View","engine_full":"","comment":"wow-sink-format:1","modified":"2026-01-01 00:00:00","columns":"4"}""",
        ).joinToString("\n")
        val client = mockk<Client>()
        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
            val sql = firstArg<String>()
            val table = secondArg<Map<String, Any>>()["table"]?.toString()
            when {
                "LEFT JOIN" in sql -> responseOf(listBody)
                "EXISTS TABLE" in sql -> responseOf("""{"result":0}""" + "\n")
                "FROM system.columns" in sql -> responseOf("""{"name":"tenant_id","type":"String"}""" + "\n")
                "SELECT engine, sorting_key FROM system.tables" in sql -> responseOf(localRows[table].orEmpty())
                "SELECT engine, engine_full, sorting_key FROM system.tables" in sql ->
                    responseOf((backingRows[table] ?: localRows[table]).orEmpty())
                "FROM system.tables" in sql -> responseOf(viewRows[table].orEmpty())
                else -> error("Unexpected SQL: $sql")
            }
        }
        return client
    }

    @Test
    fun `catalogRowOf parses path_types JSON array and handles empty or malformed values`() {
        val mapper = JsonMapper.builder().build()
        fun rowJson(pathTypes: String, declaredPaths: String = "[]", cols: String = "[]") = mapper.readTree(
            """{
                "database":"db","table":"billing__invoice__state","table_uuid":"u1","role":"state",
                "service":"billing","context":"billing","aggregate":"invoice","ownership":"TENANT",
                "tenant_column":"tenant_id","owner_column":"","space_column":"","sensitive":[],
                "references":[],"event_revisions":{},"fingerprint":"fp1","columns_hash":"h1",
                "columns":$cols,"written_at":"t1","writer":"wow_sink","access":"default",
                "declared_paths":$declaredPaths,"access_attributes":[],"access_policy_mode":"",
                "access_policy_digest":"","access_policy_rule":"","path_types":$pathTypes
            }""",
        )
        val parsed = ClickHouseWarehouseCatalog.catalogRowOf(
            rowJson(
                pathTypes = "\"[{\\\"path\\\":\\\"state.items\\\",\\\"kind\\\":\\\"array\\\",\\\"arrayDepth\\\":0}," +
                    "{\\\"path\\\":\\\"state.items.amount\\\",\\\"kind\\\":\\\"scalar\\\"," +
                    "\\\"valueType\\\":\\\"number\\\",\\\"format\\\":\\\"decimal\\\",\\\"arrayDepth\\\":1}]\"",
                declaredPaths = "[\"state.items\",\"state.items.amount\"]",
                cols = "[{\"name\":\"tenant_id\",\"type\":\"String\"},{\"name\":\"state\",\"type\":\"String\"}]",
            ),
        )
        parsed.pathTypes.assert().containsExactly(
            SourcePathType("state.items", SourcePathType.ARRAY, arrayDepth = 0),
            SourcePathType("state.items.amount", SourcePathType.SCALAR, "number", "decimal", arrayDepth = 1),
        )
        ClickHouseWarehouseCatalog.catalogRowOf(rowJson("\"\"")).pathTypes.assert().isEmpty()
        ClickHouseWarehouseCatalog.catalogRowOf(rowJson("\"   \"")).pathTypes.assert().isEmpty()
        ClickHouseWarehouseCatalog.catalogRowOf(rowJson("\"[]\"")).pathTypes.assert().isEmpty()
        // Absent or null path_types stays empty for rolling upgrades.
        val withoutPathTypes = (rowJson("\"\"") as tools.jackson.databind.node.ObjectNode).apply {
            remove("path_types")
        }
        ClickHouseWarehouseCatalog.catalogRowOf(withoutPathTypes).pathTypes.assert().isEmpty()
        ClickHouseWarehouseCatalog.catalogRowOf(rowJson("null")).pathTypes.assert().isEmpty()
        // Unknown kind, extra keys, null/empty valueType/format, and omitted arrayDepth remain accepted.
        ClickHouseWarehouseCatalog.catalogRowOf(
            rowJson(
                "\"[{\\\"path\\\":\\\"state.a\\\",\\\"kind\\\":\\\"future_kind\\\"," +
                    "\\\"valueType\\\":null,\\\"format\\\":\\\"\\\",\\\"extra\\\":true}]\"",
            ),
        ).pathTypes.assert().containsExactly(SourcePathType("state.a", "future_kind"))

        // Malformed path_types values record parseProblems (never throwing or quoting content) for CatalogTrust.
        listOf(
            "123" to "123",
            "\"{\\\"a\\\":\\\"Int64\\\"}\"" to "Int64",
            "\"{}\"" to "{}",
            "\"null\"" to "null",
            "\"[1]\"" to "[1]",
            "\"{not-json-secret\"" to "not-json-secret",
            "\"[{\\\"path\\\":\\\"state.secret\\\"\"" to "state.secret",
            "\"[{\\\"path\\\":\\\"\\\",\\\"kind\\\":\\\"scalar\\\"}]\"" to "scalar",
            "\"[{\\\"path\\\":123,\\\"kind\\\":\\\"scalar\\\"}]\"" to "scalar",
            "\"[{\\\"kind\\\":\\\"scalar\\\"}]\"" to "scalar",
            "\"[{\\\"path\\\":\\\"state.secret\\\"}]\"" to "state.secret",
            "\"[{\\\"path\\\":\\\"state.secret\\\",\\\"kind\\\":\\\"\\\"}]\"" to "state.secret",
            "\"[{\\\"path\\\":\\\"state.secret\\\",\\\"kind\\\":123}]\"" to "state.secret",
            "\"[{\\\"path\\\":\\\"state.secret\\\",\\\"kind\\\":\\\"scalar\\\",\\\"valueType\\\":123}]\"" to "state.secret",
            "\"[{\\\"path\\\":\\\"state.secret\\\",\\\"kind\\\":\\\"scalar\\\",\\\"format\\\":123}]\"" to "state.secret",
            "\"[{\\\"path\\\":\\\"state.secret\\\",\\\"kind\\\":\\\"scalar\\\",\\\"arrayDepth\\\":-1}]\"" to "state.secret",
            "\"[{\\\"path\\\":\\\"state.secret\\\",\\\"kind\\\":\\\"scalar\\\",\\\"arrayDepth\\\":\\\"1\\\"}]\"" to "state.secret",
            "\"[{\\\"path\\\":\\\"state.secret\\\",\\\"kind\\\":\\\"scalar\\\",\\\"arrayDepth\\\":1.5}]\"" to "state.secret",
            "\"[{\\\"path\\\":\\\"state.secret\\\",\\\"kind\\\":\\\"scalar\\\",\\\"arrayDepth\\\":99999999999999}]\"" to "state.secret",
            "\"[{\\\"path\\\":\\\"state.secret\\\",\\\"kind\\\":\\\"scalar\\\",\\\"arrayDepth\\\":null}]\"" to "state.secret",
        ).forEach { (bad, secret) ->
            val badRow = ClickHouseWarehouseCatalog.catalogRowOf(rowJson(bad))
            badRow.pathTypes.assert().describedAs(bad).isEmpty()
            badRow.parseProblems.assert().describedAs(bad).hasSize(1)
            badRow.parseProblems.single().assert().describedAs(bad)
                .contains("db", "billing__invoice__state", "wow_sink", "path_types")
                .doesNotContain(secret)
        }
    }

    @Test
    fun `Merge, Buffer, and Alias tables and state_flat views over them are classified as UNSUPPORTED`(): Unit =
        runBlocking {
            val backingRows = mapOf(
                "shop__merged__state" to """{"engine":"Merge","engine_full":"Merge('db', 'shop__order__state_.*')"}""" + "\n",
                "shop__buffered__state" to """{"engine":"Buffer","engine_full":"Buffer('db', 'shop__order__state', 16, 10, 100, 10000, 1000000, 10000000, 100000000)"}""" + "\n",
                "shop__aliased__state" to """{"engine":"Alias","engine_full":"Alias('db', 'shop__order__state')"}""" + "\n",
            )
            val tableRows = mapOf(
                "shop__merged__state" to """{"uuid":"u1","engine":"Merge","engine_full":"Merge('db', 'shop__order__state_.*')","comment":""}""" + "\n",
                "shop__buffered__state" to """{"uuid":"u2","engine":"Buffer","engine_full":"Buffer('db', 'shop__order__state', 16, 10, 100, 10000, 1000000, 10000000, 100000000)","comment":""}""" + "\n",
                "shop__aliased__state" to """{"uuid":"u5","engine":"Alias","engine_full":"Alias('db', 'shop__order__state')","comment":""}""" + "\n",
                "shop__merged__state_flat" to """{"uuid":"u3","engine":"View","engine_full":"","comment":"wow-sink-format:1"}""" + "\n",
                "shop__buffered__state_flat" to """{"uuid":"u4","engine":"View","engine_full":"","comment":"wow-sink-format:1"}""" + "\n",
                "shop__aliased__state_flat" to """{"uuid":"u6","engine":"View","engine_full":"","comment":"wow-sink-format:1"}""" + "\n",
            )
            val client = mockk<Client>()
            every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
                val sql = firstArg<String>()
                val table = secondArg<Map<String, Any>>()["table"]?.toString()
                when {
                    "FROM system.columns" in sql -> responseOf("""{"name":"tenant_id","type":"String"}""" + "\n")
                    "SELECT engine, engine_full FROM system.tables" in sql -> responseOf(backingRows[table].orEmpty())
                    "FROM system.tables" in sql -> responseOf(tableRows[table].orEmpty())
                    else -> error("Unexpected SQL: $sql")
                }
            }
            val catalog = ClickHouseWarehouseCatalog(client, "ch", listOf("db"))
            listOf("merged" to "Merge", "buffered" to "Buffer", "aliased" to "Alias").forEach { (kind, engine) ->
                val direct = checkNotNull(catalog.table("db", "shop__${kind}__state"))
                direct.readMode.assert().describedAs(engine).isEqualTo(TableReadMode.UNSUPPORTED)
                direct.readProblem.assert().describedAs(
                    engine
                ).contains("[$engine]", "read the table behind it instead")

                val flat = checkNotNull(catalog.table("db", "shop__${kind}__state_flat"))
                flat.readMode.assert().describedAs("$engine flat").isEqualTo(TableReadMode.UNSUPPORTED)
                flat.readProblem.assert().describedAs("$engine flat")
                    .contains("shop__${kind}__state", "[$engine]", "read the table behind it instead")
            }
        }

    @Test
    fun `watchSnapshot isolates per-database Distributed local lookup failures and preserves cross-db Distributed links on batch fallback`(): Unit =
        runBlocking {
            var failBatchScan = false
            val catalog = ClickHouseWarehouseCatalog(
                watchFallbackClient { failBatchScan },
                "ch",
                listOf("bad_db", "local_db", "dist_db"),
            )

            val isolated = catalog.watchSnapshot()
            isolated.getValue("bad_db").failure.assert().isInstanceOf(IllegalStateException::class.java)
            isolated.getValue("bad_db").tables.assert().isEmpty()
            isolated.getValue("local_db").changes.assert().isEqualTo(mapOf("part" to "t1|7"))
            isolated.getValue("dist_db").changes.assert().isEqualTo(mapOf("whole" to "local_db.part=t1|7"))

            failBatchScan = true
            val fallback = catalog.watchSnapshot()
            val badFailure = checkNotNull(fallback.getValue("bad_db").failure)
            badFailure.assert().isInstanceOf(StorageUnavailableException::class.java)
            generateSequence<Throwable>(badFailure) { it.cause }.any { it is IOException }.assert().isTrue()
            fallback.getValue("bad_db").tables.assert().isEmpty()
            fallback.getValue("local_db").tables.map { it.name }.assert().containsExactly("part")
            fallback.getValue("local_db").changes.assert().isEqualTo(mapOf("part" to "t1|7"))
            fallback.getValue("dist_db").tables.map { it.name }.assert().containsExactly("whole")
            fallback.getValue("dist_db").changes.assert().isEqualTo(mapOf("whole" to "local_db.part=t1|7"))
        }

    private fun watchFallbackClient(failBatchScan: () -> Boolean): Client {
        val badRows = listOf(
            watchRow(
                "bad_db",
                "dist_orders",
                "Distributed",
                "Distributed('c', 'outside', 'local_orders', sipHash64(id))",
            ),
            watchRow("bad_db", "second_table", "MergeTree", sortingKey = "id"),
        ).joinToString("\n")
        val localRows = listOf(
            watchRow("local_db", "part", "ReplacingMergeTree", sortingKey = "id"),
            watchRow("local_db", "wow_catalog", "ReplacingMergeTree"),
        ).joinToString("\n")
        val distRow = watchRow("dist_db", "whole", "Distributed", "Distributed('c', 'local_db', 'part', sipHash64(id))")
        val batchScanBody = listOf(badRows, localRows, distRow).joinToString("\n")
        val client = mockk<Client>()
        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
            val sql = firstArg<String>()
            val params = secondArg<Map<String, Any>>()
            when {
                "database IN {databases:Array(String)}" in sql && "LEFT JOIN" in sql -> {
                    val dbs = params["databases"] as List<*>
                    when {
                        dbs.size > 1 && failBatchScan() ->
                            CompletableFuture.failedFuture(IOException("batch scan failed"))
                        dbs.size > 1 -> responseOf(batchScanBody)
                        dbs == listOf("bad_db") -> CompletableFuture.failedFuture(IOException("bad_db failed"))
                        dbs == listOf("local_db") -> responseOf(localRows)
                        dbs == listOf("dist_db") -> responseOf(distRow)
                        else -> error("Unexpected databases: $dbs")
                    }
                }
                "SELECT engine, sorting_key FROM system.tables" in sql ->
                    CompletableFuture.failedFuture(IllegalStateException("local engine lookup failed"))
                "EXISTS TABLE" in sql -> responseOf("""{"result":0}""" + "\n")
                "GROUP BY `table`" in sql -> responseOf("""{"table":"part","written_at":"t1","rows":"7"}""")
                else -> error("Unexpected SQL: $sql")
            }
        }
        return client
    }

    private fun watchRow(
        database: String,
        name: String,
        engine: String,
        engineFull: String = "",
        sortingKey: String = "",
    ) = """{"database":"$database","name":"$name","uuid":"u-$name","engine":"$engine",""" +
        """"engine_full":"$engineFull","comment":"","sorting_key":"$sortingKey",""" +
        """"modified":"2026-01-01 00:00:00","columns":"1"}"""

    @Test
    fun `watchSnapshot propagates CancellationException from batch scan, table lookup, and fallback`(): Unit =
        runBlocking {
            val cancellingBatch = mockk<Client>()
            every { cancellingBatch.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } returns
                CompletableFuture.failedFuture(CancellationException("cancelled"))
            assertThrows<CancellationException> {
                runBlocking { ClickHouseWarehouseCatalog(cancellingBatch, "ch", listOf("db")).watchSnapshot() }
            }

            val cancellingLookup = mockk<Client>()
            every { cancellingLookup.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
                val sql = firstArg<String>()
                if ("LEFT JOIN" in sql) {
                    responseOf(
                        """{"database":"db","name":"dist","uuid":"u1","engine":"Distributed",""" +
                            """"engine_full":"Distributed('c', 'outside', 'local', sipHash64(id))",""" +
                            """"comment":"","sorting_key":"","modified":"0","columns":"1"}""",
                    )
                } else {
                    CompletableFuture.failedFuture(CancellationException("cancelled"))
                }
            }
            assertThrows<CancellationException> {
                runBlocking { ClickHouseWarehouseCatalog(cancellingLookup, "ch", listOf("db")).watchSnapshot() }
            }

            val cancellingFallback = mockk<Client>()
            var fallbackCalls = 0
            every { cancellingFallback.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
                if (fallbackCalls++ == 0) {
                    CompletableFuture.failedFuture(IOException("batch failed"))
                } else {
                    CompletableFuture.failedFuture(CancellationException("cancelled"))
                }
            }
            assertThrows<CancellationException> {
                runBlocking { ClickHouseWarehouseCatalog(cancellingFallback, "ch", listOf("db")).watchSnapshot() }
            }
        }

    private fun spread(database: String, name: String, definition: String) =
        """{"database":"$database","name":"$name","engine_full":"$definition"}"""
}
