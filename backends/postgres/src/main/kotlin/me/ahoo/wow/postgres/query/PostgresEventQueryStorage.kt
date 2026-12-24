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

package me.ahoo.wow.postgres.query

import kotlinx.coroutines.CoroutineDispatcher
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.postgres.AggregateLogTable
import me.ahoo.wow.postgres.PostgresEventLogTables
import me.ahoo.wow.postgres.PostgresLogAccessColumn
import me.ahoo.wow.query.backend.CachedQueryBindings
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryFieldBindingTemplate
import me.ahoo.wow.query.schema.QueryPathSegment
import me.ahoo.wow.query.schema.QueryPathTemplate
import me.ahoo.wow.query.schema.QueryStorageAdapter
import me.ahoo.wow.query.schema.QueryStorageFacts
import me.ahoo.wow.query.schema.QueryValueBindings
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.json.query.EventFields
import me.ahoo.wow.spi.json.query.EventStreamFields
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.sql.ResultSet
import javax.sql.DataSource

/**
 * The `events` query storage of one bounded context on PostgreSQL: the [PostgresQueryBackend] of each
 * of its aggregate types over that aggregate's own log table (`wow_log__<ctx>__<agg>`), which
 * `PostgresEventLog` appends to, with the facts of [PostgresEventStorageAdapter]. One record per stream, as stored.
 *
 * The log is the write store: its indexes are the version key `(tenant_id, aggregate_id, version)`, the request key
 * `(tenant_id, request_id)`, the position `(partition, sequence)` and those of the access attributes, each partial on
 * the attribute holding a value ([PostgresQueryIndexes.planLog]), so a query under an access policy uses its
 * attributes' indexes, and any other that does not pin the aggregate (or the request) scans the aggregate type's
 * table. The entry's budget bounds it (`statement_timeout`, sizes, the count limit); an analytics-heavy deployment
 * serves the model from Elasticsearch (`query.events.store`), whose sink indexes the streams.
 */
@InternalWowApi
class PostgresEventQueryStorage @JvmOverloads constructor(
    private val dataSource: DataSource,
    val context: String,
    val options: PostgresQueryOptions = PostgresQueryOptions(),
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    /**
     * Asked when a query finds an aggregate type's table missing: it throws the refusal of one the store holds, and
     * returns for one that does not exist yet, which is answered as empty.
     */
    private val missed: (AggregateType) -> Unit = {},
) : CachedQueryBindings<AggregateType>({ it }) {
    private val tables = PostgresEventLogTables(context)

    /** The log table of [aggregateName], quoted. */
    fun table(aggregateName: String): String = tables.aggregate(aggregateName).log

    override fun createBinding(key: AggregateType): QueryBackendBinding<PostgresQueryBackend> {
        require(key.context == context) { "$key is not in context $context." }
        return QueryBackendBinding(
            PostgresQueryBackend(
                key,
                dataSource,
                table(key.name),
                options,
                dispatcher,
                PostgresEventQueryLayout.EVENTS,
            ) { missed(key) },
            PostgresEventStorageAdapter,
        )
    }
}

/**
 * The fields of a log table (`AggregateLogTable`), by physical name: each system field of a stream its
 * column, the operator's three columns as `operatorId`, `operatorTenantId` and `operatorActedElsewhere`, the access
 * attributes the nullable `jsonb` column `access`, and the events
 * the one `jsonb` column `events`, each `{name, revision, body}`.
 */
internal object PostgresEventQueryExpressions : PostgresQueryExpressions(
    columns = mapOf(
        EventStreamFields.TENANT_ID to "tenant_id",
        EventStreamFields.AGGREGATE_ID to "aggregate_id",
        EventStreamFields.VERSION to "version",
        EventStreamFields.COMMIT_TIME to "commit_time",
        EventStreamFields.COMMAND_ID to "command_id",
        EventStreamFields.REQUEST_ID to "request_id",
        EventStreamFields.COMMAND_TYPE to "command_type",
        EventStreamFields.OWNER_ID to "owner_id",
        EventStreamFields.SPACE_ID to "space_id",
        PostgresEventQueryLayout.OPERATOR_ID to "operator_id",
        PostgresEventQueryLayout.OPERATOR_TENANT_ID to "operator_tenant_id",
        PostgresEventQueryLayout.OPERATOR_ACTED_ELSEWHERE to "operator_acted_elsewhere",
        EventStreamFields.ACCESS to "access",
        EventStreamFields.EVENTS to "events",
    ),
    columnTypes = mapOf(
        EventStreamFields.TENANT_ID to PostgresQueryType.TEXT,
        EventStreamFields.AGGREGATE_ID to PostgresQueryType.TEXT,
        EventStreamFields.VERSION to PostgresQueryType.INTEGER,
        EventStreamFields.COMMIT_TIME to PostgresQueryType.BIGINT,
        EventStreamFields.COMMAND_ID to PostgresQueryType.TEXT,
        EventStreamFields.REQUEST_ID to PostgresQueryType.TEXT,
        EventStreamFields.COMMAND_TYPE to PostgresQueryType.TEXT,
        EventStreamFields.OWNER_ID to PostgresQueryType.TEXT,
        EventStreamFields.SPACE_ID to PostgresQueryType.TEXT,
        PostgresEventQueryLayout.OPERATOR_ID to PostgresQueryType.TEXT,
        PostgresEventQueryLayout.OPERATOR_TENANT_ID to PostgresQueryType.TEXT,
        PostgresEventQueryLayout.OPERATOR_ACTED_ELSEWHERE to PostgresQueryType.BOOLEAN,
        EventStreamFields.ACCESS to PostgresQueryType.JSONB,
        EventStreamFields.EVENTS to PostgresQueryType.JSONB,
    ),
    notNullFields = setOf(
        EventStreamFields.TENANT_ID,
        EventStreamFields.AGGREGATE_ID,
        EventStreamFields.VERSION,
        EventStreamFields.COMMIT_TIME,
        EventStreamFields.COMMAND_ID,
        EventStreamFields.REQUEST_ID,
        EventStreamFields.COMMAND_TYPE,
        EventStreamFields.EVENTS,
    ),
    // The log declares these text columns without `COLLATE "C"` (`PostgresEventLogTables`), and no planned index leads
    // with one: the access attributes' indexes read `access`.
    collatedFields = setOf(
        EventStreamFields.COMMAND_ID,
        EventStreamFields.COMMAND_TYPE,
        EventStreamFields.OWNER_ID,
        EventStreamFields.SPACE_ID,
        PostgresEventQueryLayout.OPERATOR_ID,
        PostgresEventQueryLayout.OPERATOR_TENANT_ID,
    ),
)

/** How a log table is read as the `events` model's records. */
internal object PostgresEventQueryLayout {
    const val OPERATOR_ID: String = "operatorId"
    const val OPERATOR_TENANT_ID: String = "operatorTenantId"
    const val OPERATOR_ACTED_ELSEWHERE: String = "operatorActedElsewhere"

    private const val COLUMNS = "tenant_id, aggregate_id, version, commit_time, command_id, request_id, command_type, " +
        "owner_id, space_id, operator_id, operator_tenant_id, operator_acted_elsewhere, access"
    private val nodes: JsonNodeFactory = JsonNodeFactory.instance

    /**
     * The log table: by tenant, aggregate and version, its key, the order a list's and a cursor's page ends with (a
     * cursor needs a total order, and this one is its index's); the events only read when the projection keeps them.
     * An edge metric's ties are by aggregate, tenant and version instead, the aggregation tie order every backend
     * answers by (#7933).
     */
    val EVENTS: PostgresQueryLayout = PostgresQueryLayout(
        expressions = PostgresEventQueryExpressions,
        select = { projection -> "SELECT $COLUMNS" + if (projection.keepsEvents()) ", events" else "" },
        tieBreakers = listOf(
            EventStreamFields.TENANT_ID to "tenant_id",
            EventStreamFields.AGGREGATE_ID to "aggregate_id",
            EventStreamFields.VERSION to "version",
        ),
        edgeTieBreakers = listOf("aggregate_id", "tenant_id", "version"),
        tenant = EventStreamFields.TENANT_ID,
        record = ::record,
        // A void ([me.ahoo.wow.spi.log.EventLog.voidRequest]) holds a request key in the table and is no stream.
        scope = "version IS NOT NULL",
    )

    private fun Projection.keepsEvents(): Boolean = if (include.isEmpty()) {
        exclude.none { it.path == EventStreamFields.EVENTS }
    } else {
        include.any { it.path == EventStreamFields.EVENTS }
    }

    /** The stream of [row] as stored, its events `{name, revision, body}`; the events only when [projection] keeps them. */
    fun record(row: ResultSet, projection: Projection): ObjectNode = nodes.objectNode().apply {
        put(EventStreamFields.AGGREGATE_ID, row.getString("aggregate_id"))
        put(EventStreamFields.TENANT_ID, row.getString("tenant_id"))
        put(EventStreamFields.VERSION, row.getInt("version"))
        put(EventStreamFields.COMMIT_TIME, row.getLong("commit_time"))
        put(EventStreamFields.COMMAND_ID, row.getString("command_id"))
        put(EventStreamFields.REQUEST_ID, row.getString("request_id"))
        put(EventStreamFields.COMMAND_TYPE, row.getString("command_type"))
        put(EventStreamFields.OWNER_ID, row.getString("owner_id"))
        put(EventStreamFields.SPACE_ID, row.getString("space_id"))
        val operator = row.getString("operator_id")
        if (operator == null) {
            putNull(EventStreamFields.OPERATOR)
        } else {
            putObject(EventStreamFields.OPERATOR)
                .put("id", operator)
                .put("tenantId", row.getString("operator_tenant_id"))
                .put("actedElsewhere", row.getBoolean("operator_acted_elsewhere"))
        }
        val access = PostgresLogAccessColumn.of(row.getString("access"))
        if (access == null) {
            putNull(EventStreamFields.ACCESS)
        } else {
            set(EventStreamFields.ACCESS, AccessValues.json(access))
        }
        if (projection.keepsEvents()) {
            val events = putArray(EventStreamFields.EVENTS)
            WowJson.mapper.readTree(row.getString("events")).forEach { event ->
                events.addObject()
                    .put(EventFields.NAME, event.get(EventFields.NAME).asString())
                    .put(EventFields.REVISION, event.get(EventFields.REVISION).asInt())
                    .set(EventFields.BODY, event.get(EventFields.BODY))
            }
        }
    }
}

/**
 * What a log table proves about an `events` query model, for the table this module creates: each
 * logical path bound to its physical field ([PostgresEventQueryExpressions]): a system field to its column,
 * `operator.id`, `operator.tenantId` and `operator.actedElsewhere` to its columns (`operator` itself to the id,
 * for its presence), and a path below `events[].body` to itself, the log storing an event's data under `body`. Each
 * path is granted what the snapshot table grants a path of its type ([PostgresSnapshotStorageAdapter.capabilitiesOf]):
 * no full-text search, no sort or aggregation of a multi-valued path, element scopes on `events` and their expansion.
 */
internal object PostgresEventStorageAdapter : QueryStorageAdapter {
    private val OPERATOR = QueryPathSegment.Property(EventStreamFields.OPERATOR)

    private val OPERATOR_COLUMNS = mapOf(
        "id" to PostgresEventQueryLayout.OPERATOR_ID,
        "tenantId" to PostgresEventQueryLayout.OPERATOR_TENANT_ID,
        "actedElsewhere" to PostgresEventQueryLayout.OPERATOR_ACTED_ELSEWHERE,
    )

    override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts {
        val leads = PostgresSnapshotStorageAdapter.sortLeads(
            logicalSchema,
            AggregateLogTable.INDEX_LEADS,
            PostgresEventQueryExpressions,
        )
        return QueryStorageFacts(
            bindings = logicalSchema.values.filterKeys { it.segments.isNotEmpty() }.mapValues { (path, value) ->
                val physical = physical(path)
                val type = (physical.segments.singleOrNull() as? QueryPathSegment.Property)?.name
                    ?.let(PostgresEventQueryExpressions.COLUMN_TYPES::get)
                    ?: PostgresQueryType.of(value)
                val capabilities = if (path.segments == listOf(OPERATOR)) {
                    setOf(QueryCapability.PRESENCE)
                } else {
                    PostgresSnapshotStorageAdapter.capabilitiesOf(value, type)
                }
                val bindings = capabilities.associateWith { capability ->
                    val indexed = PostgresSnapshotStorageAdapter.sortIndexed(capability, path, leads)
                    QueryFieldBindingTemplate(physical, setOf(type.storageType), indexed = indexed)
                }
                QueryValueBindings(bindings, path, path)
            },
            storage = PostgresSnapshotStorageAdapter.SUPPORT,
        )
    }

    /** The physical path of [path]: see the class. */
    private fun physical(path: QueryPathTemplate): QueryPathTemplate {
        val segments = path.segments
        if (segments.firstOrNull() == OPERATOR) {
            val column = (segments.getOrNull(1) as? QueryPathSegment.Property)?.name?.let(OPERATOR_COLUMNS::get)
                ?: PostgresEventQueryLayout.OPERATOR_ID
            return QueryPathTemplate(listOf(QueryPathSegment.Property(column)))
        }
        return path
    }
}
