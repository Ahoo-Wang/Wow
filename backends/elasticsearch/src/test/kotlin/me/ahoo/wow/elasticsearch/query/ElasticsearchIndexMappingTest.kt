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

package me.ahoo.wow.elasticsearch.query

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch._types.mapping.Property
import co.elastic.clients.elasticsearch._types.mapping.TypeMapping
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesAsyncClient
import co.elastic.clients.elasticsearch.indices.GetIndicesSettingsRequest
import co.elastic.clients.elasticsearch.indices.GetIndicesSettingsResponse
import co.elastic.clients.elasticsearch.indices.GetMappingRequest
import co.elastic.clients.elasticsearch.indices.GetMappingResponse
import co.elastic.clients.elasticsearch.indices.IndexState
import co.elastic.clients.elasticsearch.indices.get_mapping.IndexMappingRecord
import co.elastic.clients.json.jackson.JacksonJsonpMapper
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapterFixtures.logical
import me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapterFixtures.scalar
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotIndex
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.Ddl
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.StringReader
import java.util.concurrent.CompletableFuture

/** What a mapping says of each field, as the storage facts read it: every field kind and option the walk knows. */
class ElasticsearchIndexMappingTest {
    private fun mapping(json: String): TypeMapping = TypeMapping.of { it.withJson(StringReader(json)) }

    private val rich = mapping(
        """
        {
          "_source": { "includes": ["state.*", "tenantId"], "excludes": ["state.secret*"] },
          "runtime": {
            "total": { "type": "double" },
            "flag": { "type": "boolean" },
            "day": { "type": "date" },
            "address": { "type": "ip" },
            "label": { "type": "keyword" },
            "count": { "type": "long" },
            "point": { "type": "geo_point" },
            "parts": { "type": "composite", "fields": { "a": { "type": "keyword" }, "b": { "type": "geo_point" } } }
          },
          "properties": {
            "tenantId": { "type": "keyword", "null_value": "none", "normalizer": "lowercase" },
            "alias": { "type": "alias", "path": "tenantId" },
            "state": {
              "properties": {
                "text": { "type": "text", "fielddata": true, "fields": { "keyword": { "type": "keyword" } } },
                "plain": { "type": "text" },
                "wild": { "type": "wildcard", "null_value": "x" },
                "flat": { "type": "flattened", "null_value": "x", "doc_values": false },
                "constant": { "type": "constant_keyword", "value": "c" },
                "counted": { "type": "counted_keyword", "index": false },
                "flag": { "type": "boolean", "null_value": false, "index": false },
                "b": { "type": "byte", "null_value": 1 },
                "s": { "type": "short", "null_value": 1 },
                "i": { "type": "integer", "null_value": 1 },
                "l": { "type": "long", "null_value": 1, "doc_values": false },
                "tuned": { "type": "long", "doc_values": { "multi_value": true } },
                "kept": { "type": "long", "doc_values": true },
                "u": { "type": "unsigned_long", "null_value": 1 },
                "h": { "type": "half_float", "null_value": 1.5 },
                "f": { "type": "float", "null_value": 1.5 },
                "d": { "type": "double", "null_value": 1.5 },
                "scaled": { "type": "scaled_float", "scaling_factor": 100, "null_value": 1.5 },
                "tokens": { "type": "token_count", "analyzer": "standard", "null_value": 0 },
                "day": { "type": "date", "null_value": "2020-01-01", "index": false },
                "nanos": { "type": "date_nanos", "null_value": "2020-01-01" },
                "ip": { "type": "ip", "null_value": "127.0.0.1" },
                "geo": { "type": "geo_point", "null_value": "0,0" },
                "pt": { "type": "point", "null_value": "0,0" },
                "range": { "type": "integer_range", "index": false },
                "suggest": { "type": "search_as_you_type" },
                "version": { "type": "version" },
                "secretKey": { "type": "keyword" },
                "off": { "type": "object", "enabled": false, "properties": { "inner": { "type": "keyword" } } },
                "lines": { "type": "nested", "properties": { "sku": { "type": "keyword" } } }
              }
            }
          }
        }
        """,
    )

    @Test
    fun `the walk reads every field kind and option`() {
        val mapping = ElasticsearchIndexMapping.from("index", rich, maxResultWindow = 50, singleShard = true)
        mapping.maxResultWindow.assert().isEqualTo(50)
        mapping.singleShard.assert().isTrue()
        mapping.provisional.assert().isFalse()
        mapping.fullProjectionAvailable.assert().isFalse()
        val fields = mapping.fields
        fields.getValue("tenantId").normalizer.assert().isEqualTo("lowercase")
        fields.getValue("tenantId").nullValue.assert().isNotNull()
        fields.getValue("alias").kind.assert().isEqualTo(Property.Kind.Keyword)
        fields.getValue("state.text").sortable.assert().isTrue()
        fields.getValue("state.text").multiFields.assert().containsExactly("state.text.keyword")
        fields.getValue("state.plain").aggregatable.assert().isFalse()
        fields.getValue("state.flat").sortable.assert().isFalse()
        fields.getValue("state.constant").aggregatable.assert().isTrue()
        fields.getValue("state.counted").indexed.assert().isFalse()
        fields.getValue("state.flag").indexed.assert().isFalse()
        fields.getValue("state.l").sortable.assert().isFalse()
        fields.getValue("state.l").aggregatable.assert().isFalse()
        listOf("tuned", "kept", "i").forEach {
            fields.getValue("state.$it").sortable.assert().isTrue()
            fields.getValue("state.$it").aggregatable.assert().isTrue()
        }
        fields.getValue("state.day").indexed.assert().isFalse()
        fields.getValue("state.range").indexed.assert().isFalse()
        fields.getValue("state.suggest").indexed.assert().isTrue()
        fields.getValue("state.off.inner").enabled.assert().isFalse()
        fields.getValue("state.lines").kind.assert().isEqualTo(Property.Kind.Nested)
        listOf("b", "s", "i", "u", "h", "f", "d", "scaled", "tokens", "nanos", "ip", "geo", "pt", "wild").forEach {
            fields.getValue("state.$it").nullValue.assert().isNotNull()
        }
        listOf("total", "flag", "day", "address", "label", "count", "parts.a").forEach {
            fields.getValue(it).indexed.assert().isTrue()
        }
        fields.containsKey("point").assert().isFalse()
        fields.containsKey("parts.b").assert().isFalse()
        mapping.find("state.flat.any.key")?.kind.assert().isEqualTo(Property.Kind.Flattened)
        mapping.find("state.unknown.key").assert().isNull()
        mapping.sourceAvailable("state.text").assert().isTrue()
        mapping.sourceAvailable("version").assert().isFalse()
        mapping.sourceAvailable("state.secretKey").assert().isFalse()
        mapping.sourceAvailable("state").assert().isFalse()
    }

    @Test
    fun `a disabled source projects nothing`() {
        val mapping = ElasticsearchIndexMapping.from("index", mapping("""{ "_source": { "enabled": false } }"""))
        mapping.fullProjectionAvailable.assert().isFalse()
        mapping.sourceAvailable("state").assert().isFalse()
        mapping.fieldCount.assert().isEqualTo(0)
    }

    @Test
    fun `several indices behind a name share the fields they map alike`() {
        val first = ElasticsearchIndexMapping.from(
            "a",
            mapping("""{"properties":{"x":{"type":"keyword"},"y":{"type":"long"}}}""")
        )
        val second = ElasticsearchIndexMapping.from(
            "b",
            mapping("""{"properties":{"x":{"type":"keyword"},"y":{"type":"double"}}}""")
        )
        val common = ElasticsearchIndexMapping.common("name", mapOf("a" to first, "b" to second))
        common.fields.keys.assert().containsExactly("x")
        common.singleShard.assert().isFalse()
        ElasticsearchIndexMapping.common("name", mapOf("a" to first)).assert().isSameAs(first)
        assertThrownBy<IllegalArgumentException> { ElasticsearchIndexMapping.common("name", emptyMap()) }
        val noSource = ElasticsearchIndexMapping.from("c", mapping("""{ "_source": { "enabled": false } }"""))
        assertThrownBy<IllegalArgumentException> {
            ElasticsearchIndexMapping.common("name", mapOf("a" to first, "c" to noSource))
        }
    }

    @Test
    fun `a multi-field some indices behind a name lack is left out alone, its field kept`() {
        val plain = ElasticsearchIndexMapping.from("a", mapping("""{"properties":{"name":{"type":"keyword"}}}"""))
        val withText = ElasticsearchIndexMapping.from(
            "b",
            mapping("""{"properties":{"name":{"type":"keyword","fields":{"text":{"type":"text"}}}}}"""),
        )
        ElasticsearchIndexMapping.common("name", mapOf("a" to plain, "b" to withText)).let { common ->
            common.fields.keys.assert().containsExactly("name")
            common.fields.getValue("name").multiFields.assert().isEmpty()
        }
        ElasticsearchIndexMapping.common("name", mapOf("b" to withText, "a" to plain)).let { common ->
            common.fields.keys.assert().containsExactly("name")
            common.fields.getValue("name").multiFields.assert().isEmpty()
        }
        val withTextToo = ElasticsearchIndexMapping.from(
            "c",
            mapping(
                """{"properties":{"name":{"type":"keyword","fields":{"text":{"type":"text"}}},""" +
                    """"code":{"type":"keyword","null_value":"n/a"}}}""",
            ),
        )
        val withNullValue = ElasticsearchIndexMapping.from(
            "d",
            mapping(
                """{"properties":{"name":{"type":"keyword","fields":{"text":{"type":"text"}}},""" +
                    """"code":{"type":"keyword","null_value":"n/a"}}}""",
            ),
        )
        // A null_value compares by its text, alike in both.
        ElasticsearchIndexMapping.common("name", mapOf("c" to withTextToo, "d" to withNullValue)).fields.keys
            .assert().contains("code")
        val withoutNullValue = ElasticsearchIndexMapping.from(
            "e",
            mapping("""{"properties":{"code":{"type":"keyword"}}}"""),
        )
        listOf(mapOf("c" to withTextToo, "e" to withoutNullValue), mapOf("e" to withoutNullValue, "c" to withTextToo))
            .forEach { ElasticsearchIndexMapping.common("name", it).fields.keys.assert().doesNotContain("code") }
        ElasticsearchIndexMapping.common("name", mapOf("b" to withText, "c" to withTextToo)).let { common ->
            common.fields.keys.assert().containsExactly("name", "name.text")
            common.fields.getValue("name").multiFields.assert().containsExactly("name.text")
        }
    }

    @Test
    fun `the snapshot index maps the system fields and leaves the state to its schema`() {
        val mapping = ElasticsearchIndexMapping.from(
            "snapshot",
            ElasticsearchSnapshotIndex.typeMapping(),
            provisional = true
        )
        mapping.provisional.assert().isTrue()
        mapping.fields.getValue("tenant_id").kind.assert().isEqualTo(Property.Kind.Keyword)
        mapping.fields.getValue("operator.acted_elsewhere").kind.assert().isEqualTo(Property.Kind.Boolean)
        mapping.fields.keys.filter { it.startsWith("state.") }.assert().isEmpty()
    }

    private fun jacksonMapping(json: String): TypeMapping {
        val mapper = JacksonJsonpMapper()
        return mapper.jsonProvider().createParser(StringReader(json)).use { parser ->
            TypeMapping._DESERIALIZER.deserialize(parser, mapper)
        }
    }

    private fun clientReturning(concreteIndex: String, typeMapping: TypeMapping): ElasticsearchAsyncClient {
        val mappingRecord = mockk<IndexMappingRecord> { every { mappings() } returns typeMapping }
        val mappingResponse = mockk<GetMappingResponse> {
            every { mappings() } returns mapOf(concreteIndex to mappingRecord)
        }
        val state = mockk<IndexState> { every { settings() } returns null }
        val settingsResponse = mockk<GetIndicesSettingsResponse> {
            every { settings() } returns mapOf(concreteIndex to state)
        }
        val indices = mockk<ElasticsearchIndicesAsyncClient>()
        every { indices.getMapping(any<GetMappingRequest>()) } returns
            CompletableFuture.completedFuture(mappingResponse)
        every { indices.getSettings(any<GetIndicesSettingsRequest>()) } returns
            CompletableFuture.completedFuture(settingsResponse)
        return mockk { every { indices() } returns indices }
    }

    @Test
    fun `mapping resolver rejects indices whose _meta wow_format does not match expectedLayout`(): Unit = runBlocking {
        val matching = jacksonMapping("""{ "_meta": { "wow_index": "snapshot", "wow_format": 1 }, "properties": {} }""")
        val higher = jacksonMapping("""{ "_meta": { "wow_index": "snapshot", "wow_format": 2 }, "properties": {} }""")
        val missingMeta = jacksonMapping("""{ "properties": {} }""")

        val ok = ElasticsearchIndexMappingResolver(
            clientReturning("wow_snapshot__shop__order--1", matching),
            expectedLayout = ElasticsearchSnapshotIndex.KIND to ElasticsearchSnapshotIndex.FORMAT,
        )
        ok.currentOrLoad("wow_snapshot__shop__order").indexName.assert().isEqualTo("wow_snapshot__shop__order")

        val badFormat = ElasticsearchIndexMappingResolver(
            clientReturning("wow_snapshot__shop__order--2", higher),
            expectedLayout = ElasticsearchSnapshotIndex.KIND to ElasticsearchSnapshotIndex.FORMAT,
        )
        assertThrownBy<IllegalStateException> {
            runBlocking { badFormat.currentOrLoad("wow_snapshot__shop__order") }
        }.hasMessageContaining("snapshot/2").hasMessageContaining("reads snapshot/1")

        val noMeta = ElasticsearchIndexMappingResolver(
            clientReturning("wow_snapshot__shop__order--1", missingMeta),
            expectedLayout = ElasticsearchSnapshotIndex.KIND to ElasticsearchSnapshotIndex.FORMAT,
        )
        assertThrownBy<IllegalStateException> {
            runBlocking { noMeta.currentOrLoad("wow_snapshot__shop__order") }
        }.hasMessageContaining("null/null").hasMessageContaining("reads snapshot/1")
    }

    @Test
    fun `snapshot and event queries refuse higher wow_format under both ddl none and validate`(): Unit = runBlocking {
        val type = AggregateType("shop", "order")
        val names = ElasticsearchNames()
        val logicalSchema = logical("name" to scalar(QueryValueType.STRING))

        val higherSnapshot = jacksonMapping(
            """{ "_meta": { "wow_index": "snapshot", "wow_format": 2 }, "properties": {} }""",
        )
        val higherEvents = jacksonMapping(
            """{ "_meta": { "wow_index": "events", "wow_format": 2 }, "properties": {} }""",
        )

        listOf(Ddl.NONE, Ddl.VALIDATE).forEach { ddl ->
            val snapshotClient = clientReturning("${names.snapshots(type.context, type.name)}--2", higherSnapshot)
            val snapshotQueries = ElasticsearchSnapshotQueries(snapshotClient, names, indexDdl = ddl)
            val snapshotError = assertThrows<QuerySchemaUnavailableException> {
                runBlocking { snapshotQueries.binding(type).storage.facts(logicalSchema) }
            }
            snapshotError.cause.assert().isInstanceOf(IllegalStateException::class.java)
            snapshotError.cause?.message.assert().contains("snapshot/2", "reads snapshot/1")

            val eventsClient = clientReturning("${names.events(type.context, type.name)}--2", higherEvents)
            val eventQueries = ElasticsearchEventQueries(eventsClient, names, indexDdl = ddl)
            val eventsError = assertThrows<QuerySchemaUnavailableException> {
                runBlocking { eventQueries.binding(type).storage.facts(logicalSchema) }
            }
            eventsError.cause.assert().isInstanceOf(IllegalStateException::class.java)
            eventsError.cause?.message.assert().contains("events/2", "reads events/1")
        }
    }

    @Test
    fun `mapping _meta reads owed rewrites, merges them across indices, and preserves wow_index and wow_format (#8958)`() {
        val first = ElasticsearchIndexMapping.from(
            "a",
            jacksonMapping(
                """{"_meta":{"wow_index":"snapshot","wow_format":1,"custom":"keep","wow_rewrite":{"fields":["state.a","state.a",42]}},"properties":{"x":{"type":"keyword"}}}""",
            ),
        )
        val second = ElasticsearchIndexMapping.from(
            "b",
            jacksonMapping(
                """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":{"fields":["state.b"],"covers":["state.b"],"task":"node:1"}},"properties":{"x":{"type":"keyword"}}}""",
            ),
        )
        // The array of fields a 10.0 release candidate wrote is no record: nothing it owed is carried over.
        val invalidRewrite = ElasticsearchIndexMapping.from(
            "c",
            jacksonMapping(
                """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":["state.c"]},"properties":{"x":{"type":"keyword"}}}"""
            ),
        )
        first.owedRewrites.assert().containsExactly("state.a")
        invalidRewrite.owedRewrites.assert().isEmpty()

        val merged = ElasticsearchIndexMapping.common("alias", mapOf("a" to first, "b" to second))
        merged.owedRewrites.assert().containsExactly("state.a", "state.b")
        merged.rewriteMeta.assert()
            .isEqualTo(RewriteMeta(listOf("state.a", "state.b"), covers = listOf("state.b"), task = "node:1"))
        merged.meta["wow_index"]?.stringValue().assert().isEqualTo("snapshot")
        merged.meta["wow_format"]?.intValue().assert().isEqualTo(1)

        val noDebt = ElasticsearchIndexMapping.common("alias", mapOf("c" to invalidRewrite, "d" to invalidRewrite))
        noDebt.owedRewrites.assert().isEmpty()
        noDebt.meta.containsKey("wow_rewrite").assert().isFalse()

        val withDebt = ElasticsearchIndexMapping.metaWithRewrite(
            first.meta,
            RewriteMeta(listOf("state.a", "state.b", "state.a")),
        )
        withDebt["wow_index"]?.stringValue().assert().isEqualTo("snapshot")
        withDebt["wow_format"]?.intValue().assert().isEqualTo(1)
        withDebt["custom"]?.stringValue().assert().isEqualTo("keep")
        withDebt["wow_rewrite"]?.toString().assert().isEqualTo("""{"fields":["state.a","state.b"]}""")

        val cleared = ElasticsearchIndexMapping.metaWithRewrite(first.meta, null)
        cleared["wow_index"]?.stringValue().assert().isEqualTo("snapshot")
        cleared["wow_format"]?.intValue().assert().isEqualTo(1)
        cleared["custom"]?.stringValue().assert().isEqualTo("keep")
        cleared.has("wow_rewrite").assert().isFalse()
    }
}
