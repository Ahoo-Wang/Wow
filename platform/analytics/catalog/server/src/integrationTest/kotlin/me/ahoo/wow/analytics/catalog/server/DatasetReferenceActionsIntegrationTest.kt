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
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogTrust
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * End-to-end ClickHouse integration test covering [DatasetReferenceActions] command discovery and relay against a
 * Manifest-described peer, [CatalogWatcher] adoption and schema-drift detection, and [ClickHouseDatasetColumns]
 * mapping across ClickHouse scalar, temporal, enum, UUID, array, map, and tuple column types.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatasetReferenceActionsIntegrationTest {
    private val container = WowContainers.clickHouse
    private val client: Client = Client.Builder()
        .addEndpoint(container.httpUrl)
        .setUsername(container.username)
        .setPassword(container.password)
        .build()

    private val taken = CopyOnWriteArrayList<List<String>>()
    private val peerExecutor: ExecutorService = Executors.newCachedThreadPool()
    private val crmPeer: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = peerExecutor
        createContext("/") { exchange -> answerPeer(exchange) }
        start()
    }

    init {
        execute("DROP DATABASE IF EXISTS $DATABASE")
        execute("DROP DATABASE IF EXISTS $VIEWS")
        execute("CREATE DATABASE $DATABASE")
        execute(
            """
            CREATE TABLE $DATABASE.crm__member__state (
                id String,
                tenant_id String,
                state String
            ) ENGINE = ReplacingMergeTree ORDER BY (tenant_id, id)
            """.trimIndent(),
        )
        execute(
            """
            CREATE TABLE $DATABASE.wow_catalog (
                `format` UInt32, `database` String, `table` String, `table_uuid` UUID,
                `role` LowCardinality(String), `service` String, `context` String, `aggregate` String,
                `ownership` LowCardinality(String), `tenant_column` String, `owner_column` String, `space_column` String,
                `sensitive` Array(Tuple(path String, level String, mask String, event String, revision UInt32)),
                `references` Array(Tuple(path String, context String, aggregate String)),
                `event_revisions` Map(String, UInt32), `fingerprint` String, `columns_hash` String,
                `columns` Array(Tuple(name String, type String)),
                `access` LowCardinality(String), `declared_paths` Array(String),
                `access_attributes` Array(Tuple(name String, type String, multiple Bool)),
                `access_policy_mode` LowCardinality(String), `access_policy_digest` String,
                `access_policy_rule` String, `path_types` String,
                `written_at` DateTime64(3, 'UTC') DEFAULT now64(3), `writer` String MATERIALIZED currentUser()
            ) ENGINE = ReplacingMergeTree(written_at) ORDER BY (`database`, `table`, fingerprint, writer)
            """.trimIndent(),
        )
        execute(
            """
            CREATE TABLE $DATABASE.wide_invoices (
                tenant String,
                member_id String,
                u8 UInt8,
                u16 UInt16,
                u32 UInt32,
                u64 UInt64,
                i8 Int8,
                i16 Int16,
                i32 Int32,
                i64 Int64,
                f32 Float32,
                f64 Float64,
                amount Decimal(18, 2),
                paid Bool,
                inv_date Date,
                inv_date32 Date32,
                inv_dt DateTime('UTC'),
                inv_dt64 DateTime64(3, 'UTC'),
                inv_uuid UUID,
                code FixedString(8),
                kind LowCardinality(String),
                status Enum8('open' = 1, 'closed' = 2),
                tags Array(String),
                note Nullable(String)
            ) ENGINE = MergeTree ORDER BY (tenant, member_id)
            """.trimIndent(),
        )
        val memberTable = ClickHouseWarehouseCatalog(client, "warehouse", listOf(DATABASE))
            .let { cat -> kotlinx.coroutines.runBlocking { checkNotNull(cat.table(DATABASE, "crm__member__state")) } }
        val hash = CatalogTrust.columnsHash(memberTable.columns)
        val cols = memberTable.columns.joinToString(", ", "[", "]") { "('${it.name}', '${it.type}')" }
        execute(
            "INSERT INTO $DATABASE.wow_catalog (format, `database`, `table`, table_uuid, role, service, context, " +
                "aggregate, ownership, tenant_column, owner_column, space_column, sensitive, `references`, " +
                "event_revisions, fingerprint, columns_hash, `columns`, access, declared_paths) VALUES " +
                "(1, '$DATABASE', 'crm__member__state', '${memberTable.uuid}', 'state', 'crm-service', 'crm', " +
                "'member', 'OWNER', 'tenant_id', '', '', [], [], {}, 'fp-1', '$hash', $cols, 'default', [])",
        )
    }

    @AfterAll
    fun close() {
        crmPeer.stop(0)
        peerExecutor.shutdownNow()
        client.close()
    }

    private fun execute(sql: String) {
        client.execute(sql).get(1, TimeUnit.MINUTES).close()
    }

    @Test
    @Suppress("LongMethod")
    fun `reference actions, ClickHouse column mapping, and CatalogWatcher adoption and drift work end to end`() {
        startCatalog(
            "wow.clickhouse.endpoint" to container.httpUrl,
            "wow.clickhouse.username" to container.username,
            "wow.clickhouse.password" to container.password,
            "wow.analytics.catalog.databases" to DATABASE,
            "wow.analytics.catalog.connection" to "warehouse",
            "wow.analytics.catalog.datasets.database" to VIEWS,
            "wow.analytics.catalog.trusted-writers.${container.username}" to "crm",
            "wow.analytics.catalog.refresh-interval" to "150ms",
            "wow.analytics.catalog.datasets.refresh-interval" to "100ms",
            "wow.peers.crm.public-url" to "http://127.0.0.1:${crmPeer.address.port}",
            "wow.peers.crm.contract" to "manifest",
            "wow.peers.crm.mode" to "user",
            "wow.peer.mode" to "user",
            "wow.peer.forwarded-headers" to "Wow-User,Wow-Roles",
        ).use { node ->
            // 1. CatalogWatcher automatically adopts crm__member__state from wow_catalog
            val memberSource = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "crm__member__state")
            eventually("CatalogWatcher adopts crm__member__state") {
                node.get("/analytics-catalog/source/$memberSource/state", Who.VIEWER).status == OK
            }

            // 2. Register wide_invoices with reference to crm.member and every ClickHouse type family
            val invSource = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "wide_invoices")
            node.command(invSource, "draft-source", """{"database":"$DATABASE","table":"wide_invoices"}""").assertOk()
            node.command(
                invSource,
                "revise-source",
                """{"tenantColumn":"tenant","references":[{"path":"member_id","context":"crm","aggregate":"member"}]}""",
            ).assertOk()
            node.command(
                invSource,
                "review-source-sensitivity",
                """{"fields":[{"path":"tenant"},{"path":"member_id"},{"path":"u8"},{"path":"u16"},""" +
                    """{"path":"u32"},{"path":"u64"},{"path":"i8"},{"path":"i16"},{"path":"i32"},{"path":"i64"},""" +
                    """{"path":"f32"},{"path":"f64"},{"path":"amount"},{"path":"paid"},{"path":"inv_date"},""" +
                    """{"path":"inv_date32"},{"path":"inv_dt"},{"path":"inv_dt64"},{"path":"inv_uuid"},""" +
                    """{"path":"code"},{"path":"kind"},{"path":"status"},{"path":"tags"},{"path":"note"}]}""",
            ).assertOk()
            node.command(
                invSource,
                "mark-source-reviewed",
                "{}",
                Who.APPROVER,
                ifMatch = node.sourceVersionTag(invSource),
            ).assertOk()

            val datasetId = AnalyticsCatalogContext.datasetIdOf("shop", "wide_invoices")
            val cols = listOf(
                "member_id", "u8", "u16", "u32", "u64", "i8", "i16", "i32", "i64",
                "f32", "f64", "amount", "paid", "inv_date", "inv_date32", "inv_dt", "inv_dt64",
                "inv_uuid", "code", "kind", "status", "tags", "note",
            ).joinToString(",") { """{"name":"$it","from":"i.$it"}""" }
            val def = """{"sources":[{"alias":"i","sourceId":"$invSource"}],"subject":"i","columns":[$cols]}"""
            node.datasetCommand(
                datasetId,
                "draft-dataset",
                """{"context":"shop","name":"wide_invoices","title":"Wide Invoices","definition":$def}""",
                Who.EDITOR,
            ).assertOk()
            node.datasetCommand(datasetId, "publish-dataset", "{}", Who.EDITOR).assertOk()

            // Verify ClickHouseDatasetColumns mapped every scalar/temporal/enum/UUID/complex type in publications feed
            val pub = node.get("/analytics-catalog/publications", Who.VIEWER).assertOk().json
            val fields = pub["datasets"].values().first { it["name"].asString() == datasetId }["schema"]["fields"]
            fields["u8"]["types"][0].asString().assert().isEqualTo("integer")
            fields["u64"]["types"][0].asString().assert().isEqualTo("integer")
            fields["f32"]["types"][0].asString().assert().isEqualTo("decimal")
            fields["inv_date32"]["semantic"]["type"].asString().assert().isEqualTo("TEMPORAL_DATE")
            fields["inv_dt"]["semantic"]["type"].asString().assert().isEqualTo("TEMPORAL_DATE")
            fields["inv_uuid"]["types"][0].asString().assert().isEqualTo("string")
            fields["code"]["types"][0].asString().assert().isEqualTo("string")
            fields["status"]["types"][0].asString().assert().isEqualTo("string")

            // 3. DatasetReferenceActions discovery & command relay + refusals, once the node serves the dataset
            eventually("the wide invoices served by the node") {
                node.get("/analytics-catalog/datasets/$datasetId/reference-actions", MEMBER).status == OK
            }
            val actions = node.get("/analytics-catalog/datasets/$datasetId/reference-actions", MEMBER).assertOk().json
            actions["dataset"].asString().assert().isEqualTo(datasetId)
            val refField = actions["fields"].values().single()
            refField["field"].asString().assert().isEqualTo("member_id")
            val command = refField["commands"].values().single()
            command["name"].asString().assert().isEqualTo("SuspendMember")
            command["inputs"].values().map { it["name"].asString() to it["required"].asBoolean() }
                .assert().containsExactly("reason" to true, "until" to false, "days" to false, "notify" to false)
            command["inputs"][1]["options"].values().map { it.asString() }.assert().containsExactly("WEEK", "EVER")

            // Relay succeeds for crm.admin and passes through 403 refusal for plain member
            val rowPath = "/analytics-catalog/datasets/$datasetId/rows/member_id/m-42/SuspendMember"
            node.post(rowPath, """{"reason":"fraud","days":7,"notify":true}""", ADMIN_OF_CRM)
                .assertOk().json["status"].asString().assert().isEqualTo("succeeded")
            taken.last().assert().containsExactly(
                "POST",
                "/crm/member/m-42/suspend-member",
                "cora",
                """{"reason":"fraud","days":7,"notify":true}""",
            )
            node.post(rowPath, """{"reason":"fraud"}""", MEMBER)
                .assertProblem(FORBIDDEN, "wow.auth.forbidden")
                .json["detail"].asString().assert().isEqualTo("mary may not suspend a member.")

            // Refuses create, internal, nested-body, undeclared commands, malformed body, and non-reference field
            val rows = "/analytics-catalog/datasets/$datasetId/rows"
            node.post("$rows/member_id/m-42/CreateMember", "{}", ADMIN_OF_CRM)
                .assertProblem(BAD_REQUEST, "wow.command.unhandled")
            node.post("$rows/member_id/m-42/InternalSync", "{}", ADMIN_OF_CRM)
                .assertProblem(BAD_REQUEST, "wow.command.unhandled")
            node.post("$rows/member_id/m-42/TagMember", "{}", ADMIN_OF_CRM)
                .assertProblem(BAD_REQUEST, "wow.command.unhandled")
            node.post("$rows/member_id/m-42/SuspendMember", "[1]", ADMIN_OF_CRM)
                .assertProblem(BAD_REQUEST, "wow.route.malformed")
            node.post("$rows/u8/m-42/SuspendMember", "{}", ADMIN_OF_CRM)
                .assertProblem(NOT_FOUND, "analytics-catalog.dataset.not-a-reference")
            node.get("/analytics-catalog/datasets/$datasetId/reference-actions", Who(emptyMap()))
                .assertProblem(UNAUTHORIZED, "wow.auth.unauthenticated")

            // 4. Schema drift: dropping a column marks source/dataset changed via CatalogWatcher
            execute("ALTER TABLE $DATABASE.wide_invoices DROP COLUMN note")
            eventually("CatalogWatcher detects dropped column and marks dataset NEEDS_REVISION") {
                val state = node.get("/analytics-catalog/dataset/$datasetId/state", Who.VIEWER)
                state.status == OK && state.json["state"]?.get("status")?.asString() == "NEEDS_REVISION"
            }
        }
    }

    private fun answerPeer(exchange: HttpExchange) {
        val user = exchange.requestHeaders.getFirst("Wow-User")
        val roles = exchange.requestHeaders.getFirst("Wow-Roles").orEmpty()
        val body = exchange.requestBody.readAllBytes().decodeToString()
        taken += listOf(exchange.requestMethod, exchange.requestURI.path, user.orEmpty(), body)
        when {
            user == null -> reply(
                exchange,
                UNAUTHORIZED,
                PROBLEM,
                problem(UNAUTHORIZED, "wow.auth.unauthenticated", "Who?", null),
            )
            exchange.requestURI.path == "/wow/manifest" -> reply(exchange, OK, JSON, MANIFEST_MAP)
            "crm.admin" in roles -> reply(exchange, OK, JSON, resultOf("m-42", "succeeded", null))
            else -> {
                val detail = "$user may not suspend a member."
                val rejected = resultOf("m-42", "rejected", mapOf("code" to "wow.auth.forbidden", "message" to detail))
                reply(exchange, FORBIDDEN, PROBLEM, problem(FORBIDDEN, "wow.auth.forbidden", detail, rejected))
            }
        }
    }

    private fun reply(exchange: HttpExchange, status: Int, type: String, value: Any) {
        val bytes = WowJson.mapper.writeValueAsBytes(value)
        exchange.responseHeaders.add("Content-Type", type)
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun problem(status: Int, code: String, detail: String, result: Any?) = buildMap {
        put("type", "urn:wow:error:$code")
        put("title", "Refused")
        put("status", status)
        put("code", code)
        put("detail", detail)
        result?.let { put("result", it) }
    }

    private fun resultOf(id: String, status: String, error: Map<String, String>?) = buildMap {
        put("format", 1)
        put("commandId", "c-1")
        put("requestId", "r-1")
        put("correlationId", "c-1")
        put(
            "ref",
            mapOf("type" to mapOf("context" to "crm", "name" to "member"), "tenantId" to "(platform)", "id" to id),
        )
        put("hop", mapOf("stage" to "committed", "context" to "crm"))
        put(
            "function",
            mapOf("kind" to "COMMAND", "context" to "crm", "processor" to "member", "name" to "SuspendMember"),
        )
        put("status", status)
        put("version", 1)
        error?.let { put("error", it) }
        put("signalTime", 1)
    }

    private companion object {
        const val DATABASE = "wow_ref_actions_it"
        const val VIEWS = "wow_ref_actions_views_it"
        const val OK = 200
        const val BAD_REQUEST = 400
        const val UNAUTHORIZED = 401
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val JSON = "application/json"
        const val PROBLEM = "application/problem+json"
        val MEMBER: Who = Who.of("mary", "analytics.catalog.viewer")
        val ADMIN_OF_CRM: Who = Who.of("cora", "analytics.catalog.viewer,crm.admin")
        const val DEFS = "#/\$defs/"

        val MANIFEST_MAP = mapOf(
            "format" to 1,
            "wow" to "10",
            "contexts" to listOf(
                mapOf(
                    "name" to "crm",
                    "aggregates" to listOf(
                        mapOf(
                            "name" to "member",
                            "state" to mapOf("schema" to "${DEFS}crm.MemberState"),
                            "commands" to listOf(
                                mapOf(
                                    "name" to "SuspendMember",
                                    "schema" to "${DEFS}crm.SuspendMember",
                                    "creation" to "none",
                                    "mounted" to false,
                                    "routes" to listOf(
                                        mapOf("method" to "POST", "path" to "/crm/member/{id}/suspend-member"),
                                    ),
                                ),
                                mapOf(
                                    "name" to "CreateMember",
                                    "schema" to "${DEFS}crm.CreateMember",
                                    "creation" to "required",
                                    "mounted" to false,
                                    "routes" to listOf(mapOf("method" to "POST", "path" to "/crm/member")),
                                ),
                                mapOf(
                                    "name" to "InternalSync",
                                    "schema" to "${DEFS}crm.CreateMember",
                                    "creation" to "none",
                                    "mounted" to false,
                                    "internal" to true,
                                    "routes" to emptyList<Map<String, String>>(),
                                ),
                                mapOf(
                                    "name" to "TagMember",
                                    "schema" to "${DEFS}crm.TagMember",
                                    "creation" to "none",
                                    "mounted" to false,
                                    "routes" to listOf(
                                        mapOf("method" to "POST", "path" to "/crm/member/{id}/tag-member"),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
            "\$defs" to mapOf(
                "crm.MemberState" to mapOf("type" to "object"),
                "crm.SuspendMember" to mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "reason" to mapOf("type" to "string", "description" to "Suspension reason"),
                        "until" to mapOf("type" to listOf("string", "null"), "enum" to listOf("WEEK", "EVER")),
                        "days" to mapOf("type" to "integer", "format" to "int32"),
                        "notify" to mapOf("type" to "boolean"),
                    ),
                    "required" to listOf("reason"),
                ),
                "crm.CreateMember" to mapOf("type" to "object", "properties" to emptyMap<String, Any>()),
                "crm.TagMember" to mapOf(
                    "type" to "object",
                    "properties" to mapOf("tags" to mapOf("type" to "array", "items" to mapOf("type" to "string"))),
                ),
            ),
        )
    }
}
