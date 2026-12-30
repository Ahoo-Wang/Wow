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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.clickhouse.ClickHouseColumn
import me.ahoo.wow.clickhouse.ObjectLookup
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import tools.jackson.databind.node.ObjectNode
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** An order aggregate, its state schema and its state events, for the Sink's tests. */
object SinkFixtures {
    val ORDER = AggregateType("shop", "order")

    /** The state schema of an order, as `manifest-tools` writes it into `$defs`. */
    val ORDER_STATE_SCHEMA: Map<String, Any?> = mapOf(
        "type" to "object",
        "properties" to linkedMapOf(
            "status" to mapOf("type" to "string", "enum" to listOf("CREATED", "PAID")),
            "note" to mapOf("type" to listOf("string", "null")),
            "quantity" to mapOf("type" to "integer", "format" to "int32"),
            "total" to mapOf("type" to "number", "format" to "decimal", "x-wow-decimal" to mapOf("scale" to 2)),
            "price" to mapOf("type" to "number", "format" to "decimal", "x-wow-money" to mapOf("currency" to "JPY")),
            "discount" to mapOf("type" to listOf("number", "null"), "format" to "decimal"),
            "rate" to mapOf("type" to "number"),
            "paid" to mapOf("type" to "boolean"),
            "version" to mapOf("type" to "integer", "format" to "int32"),
            "items" to mapOf("type" to "array", "items" to mapOf("type" to "string")),
            "address" to mapOf("\$ref" to "#/\$defs/Address"),
        ),
    )

    val MANIFEST = Manifest(
        contexts = listOf(
            ContextManifest(
                name = ORDER.context,
                aggregates = listOf(AggregateManifest(ORDER.name, state = StateManifest("#/\$defs/OrderState"))),
            ),
        ),
        defs = mapOf("OrderState" to ORDER_STATE_SCHEMA),
    )

    /** The state of an order at [version], with decimals [ClickHouse's JSON functions][FlatColumns] cannot read exactly. */
    fun stateOf(version: Int, total: String = "12.30"): String =
        """{"status":"CREATED","note":null,"quantity":$version,"total":$total,"price":1500,""" +
            """"discount":null,"rate":0.5,"paid":false,"version":$version,"items":["a"],""" +
            """"address":{"city":"Hangzhou","total":1.10},"big":123456789012345678901234567.123456789}"""

    fun recordOf(
        id: String = "order-1",
        version: Int = 1,
        state: String? = stateOf(version),
        tenantId: String = "tenant-1",
        type: AggregateType = ORDER,
        operator: Operator? = Operator("alice", "tenant-0", actedElsewhere = true),
        commitTime: Long = 1_760_000_000_123L + version,
        headers: Map<String, String> = mapOf("app" to "web"),
        access: Map<String, Any?>? = mapOf("owner" to "owner-1", "space" to null, "colors" to listOf("blue", "red")),
        accessVersion: Int? = if (access == null) null else version,
        accessEpoch: Int = 0,
    ): StateEventRecord = StateEventRecord(
        ref = type.ref(tenantId, id),
        version = version,
        commandId = "command-$version",
        requestId = "request-$version",
        commandType = "shop.order.PlaceOrder",
        commitTime = commitTime,
        events = listOf(
            StateEventPayload(
                "order_placed",
                1,
                WowJson.mapper.readTree("""{"total":12.30,"lines":[{"price":0.10}]}""")
            ),
            StateEventPayload("order_noted", 2, WowJson.mapper.readTree("""{"note":"fast"}""")),
        ),
        state = state?.let { PublishedState(version, "fingerprint-1", WowJson.mapper.readTree(it)) },
        scope = Scope("owner-1", null),
        deleted = false,
        access = access,
        causation = Causation("correlation-1", "upstream@1"),
        headers = headers,
        operator = operator,
        accessVersion = accessVersion,
        accessEpoch = accessEpoch,
    )
}

/** The statements of a server that is not there: records what the Sink runs, answers from [tables]. */
internal class RecordingStatements : ClickHouseStatements {
    val executed = mutableListOf<String>()
    val inserts = mutableListOf<Triple<String, String, String>>()

    /** The inserts into `wow_catalog`, apart from the records' ([inserts]). */
    val catalog = mutableListOf<Triple<String, String, String>>()
    val tables = mutableMapOf<String, List<ClickHouseColumn>>()
    var failInsert: Throwable? = null
    var failCatalog: Throwable? = null

    /** Awaited by each insert before it is recorded, when set: holds the inserts while writes queue. */
    var gate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    /** Completed by the first insert that waits on [gate]. */
    val waiting = kotlinx.coroutines.CompletableDeferred<Unit>()

    /** The comments of the views, by `database.name`, as the flat view statements executed set them. */
    val comments = mutableMapOf<String, String>()

    /** The engines [engine] answers, by table name; none for a table it has no entry for. */
    val engines = mutableMapOf<String, ClickHouseEngine>()

    /** The materialized views [view] answers, by `database.name`. */
    val views = mutableMapOf<String, ClickHouseMaterializedView>()

    /** In-memory `_state` rows keyed by `database.name` -> `(tenant_id, aggregate_id)`. */
    val stateTable = mutableMapOf<String, MutableMap<Pair<String, String>, ObjectNode>>()

    /** Objects (`database.name`) whose `EXISTS TABLE` probe reports [ObjectLookup.Hidden] (497). */
    val hidden = mutableSetOf<String>()

    var serverVersion: String? = null

    override suspend fun tableExists(database: String, name: String): ObjectLookup<Unit> = when {
        "$database.$name" in hidden -> ObjectLookup.Hidden
        "$database.$name" in tables -> ObjectLookup.Present(Unit)
        else -> ObjectLookup.Absent
    }

    override suspend fun hasLocalShard(cluster: String): Boolean? = true

    override suspend fun newestStateRow(
        database: String,
        name: String,
        maxExecutionTimeSeconds: Int?,
    ): SampledStateRow? {
        val rows = stateTable["$database.$name"]
        if (rows.isNullOrEmpty()) {
            return null
        }
        return rows.values
            .map { row ->
                val commitNode = row.get("commit_time")
                val commitTime = if (commitNode.isIntegralNumber) {
                    commitNode.longValue()
                } else {
                    LocalDateTime.parse(commitNode.stringValue(), COMMIT_TIME).toInstant(ZoneOffset.UTC).toEpochMilli()
                }
                SampledStateRow(
                    tenantId = row.get("tenant_id").stringValue(),
                    aggregateId = row.get("aggregate_id").stringValue(),
                    version = row.get("version").intValue(),
                    commandId = row.get("command_id").stringValue(),
                    commitTime = commitTime,
                )
            }
            .maxWith(compareBy<SampledStateRow>({ it.commitTime }, { it.version }))
    }

    /** Seeds a current `_state` row for [stateRows]. */
    fun seedState(database: String, name: String, row: ObjectNode) {
        val key = row.get("tenant_id").stringValue() to row.get("aggregate_id").stringValue()
        stateTable.computeIfAbsent("$database.$name") { LinkedHashMap() }[key] = row.deepCopy()
    }

    override suspend fun stateRows(
        database: String,
        name: String,
        refs: Collection<AggregateRef>,
        take: (ObjectNode) -> Boolean,
    ): Boolean {
        val table = stateTable["$database.$name"].orEmpty()
        return refs.asSequence().mapNotNull { ref -> table[ref.tenantId to ref.id]?.deepCopy() }.all(take)
    }

    override suspend fun catalogFreshness(database: String, tables: Collection<String>): List<CatalogRowFreshness> =
        emptyList()

    override suspend fun serverVersion(): String? = serverVersion

    override suspend fun snapshot(database: String, names: Collection<String>): TableMetadataSnapshot {
        val queried = names.toSet()
        val objects = LinkedHashMap<String, TableObjectMetadata>(queried.size)
        for (name in queried) {
            val present = "$database.$name" in tables
            val entry = TableObjectMetadata(
                name = name,
                uuid = if (present) uuids["$database.$name"] ?: uuidOf(name) else null,
                comment = if (present) comments["$database.$name"].orEmpty() else null,
                columns = tables["$database.$name"].orEmpty(),
                engine = engines[name],
                view = if (present) views["$database.$name"] else null,
            )
            if (entry.isPresent()) {
                objects[name] = entry
            }
        }
        return TableMetadataSnapshot(database, objects, queried)
    }

    override suspend fun visibleUuids(database: String, names: Collection<String>): Map<String, String> =
        names.filter { "$database.$it" in tables }.associateWith { uuids["$database.$it"] ?: uuidOf(it) }

    override suspend fun execute(sql: String) {
        executed += sql
        VIEW.find(sql)?.let { comments["${it.groupValues[1]}.${it.groupValues[2]}"] = it.groupValues[3] }
    }

    override suspend fun insert(table: String, token: String, write: (OutputStream) -> Unit) {
        gate?.let {
            waiting.complete(Unit)
            it.await()
        }
        val body = ByteArrayOutputStream().also(write).toString(Charsets.UTF_8)
        if (table.endsWith("`${ClickHouseCatalog.TABLE}`")) {
            failCatalog?.let { throw it }
            catalog += Triple(table, body, token)
            return
        }
        failInsert?.let { throw it }
        inserts += Triple(table, body, token)
        updateStateTable(table, body)
    }

    private fun updateStateTable(table: String, body: String) {
        val plain = table.replace("`", "")
        if (!plain.endsWith("__state")) {
            return
        }
        val rows = stateTable.computeIfAbsent(plain) { LinkedHashMap() }
        body.lineSequence().filter(String::isNotBlank).forEach { line ->
            val node = WowJson.mapper.readTree(line) as ObjectNode
            val key = node.get("tenant_id").stringValue() to node.get("aggregate_id").stringValue()
            val existing = rows[key]
            if (existing == null || compareOrder(node, existing) >= 0) {
                rows[key] = node
            }
        }
    }

    /** What `_state` replaces a row by ([ReplacingOrder]): `(version, access_as_of, access_as_of_epoch)`. */
    private fun compareOrder(left: ObjectNode, right: ObjectNode): Int {
        val byVersion = left.get("version").longValue().compareTo(right.get("version").longValue())
        if (byVersion != 0) return byVersion
        val byAsOf = (left.get("access_as_of")?.longValue() ?: 0L)
            .compareTo(right.get("access_as_of")?.longValue() ?: 0L)
        if (byAsOf != 0) return byAsOf
        return (left.get("access_as_of_epoch")?.longValue() ?: 0L)
            .compareTo(right.get("access_as_of_epoch")?.longValue() ?: 0L)
    }

    /** The uuids [snapshot] and [visibleUuids] answer instead of [uuidOf]'s, by `<database>.<name>`. */
    val uuids = mutableMapOf<String, String>()

    /** The uuid [snapshot] and [visibleUuids] answer for the table [name]. */
    fun uuidOf(name: String): String = java.util.UUID.nameUUIDFromBytes(name.toByteArray()).toString()

    /** The flat view statements executed. */
    val flatViews: List<String> get() = executed.filter { it.startsWith("CREATE OR REPLACE VIEW") }

    /** Declares every object of [schema] as the Sink expects it, each with the format in its comment. */
    fun create(schema: ClickHouseSinkSchema) {
        schema.expected.forEach {
            tables["${schema.database}.${it.name}"] =
                it.columns.orEmpty() + it.computed.map { column -> ClickHouseColumn(column.name, column.type, column.comment) }
            comments.putIfAbsent("${schema.database}.${it.name}", ClickHouseSinkSchema.FORMAT_COMMENT)
            it.view?.let { view -> views["${schema.database}.${it.name}"] = view }
        }
    }

    private companion object {
        val VIEW = Regex("^CREATE OR REPLACE VIEW `([^`]+)`\\.`([^`]+)`[\\s\\S]*\\nCOMMENT '([^']*)'$")
        val COMMIT_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
    }
}
