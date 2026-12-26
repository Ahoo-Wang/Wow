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

import co.elastic.clients.elasticsearch.indices.GetIndicesSettingsRequest
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventIndex
import me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapterFixtures.array
import me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapterFixtures.logical
import me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapterFixtures.objectValue
import me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapterFixtures.prose
import me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapterFixtures.scalar
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotIndex
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.query.EventFields
import me.ahoo.wow.spi.json.query.EventStreamFields
import me.ahoo.wow.spi.json.query.SnapshotFields
import org.junit.jupiter.api.Test

/**
 * What the pure plan of an index's state says of a mapping and a schema: the fields missing, mapped otherwise and owed
 * a rewrite, the one request that maps them, and the room they take (#10756, #10757).
 */
class ElasticsearchIndexStatePlanTest {
    private val state = ElasticsearchPayload.Root(SnapshotFields.STATE)
    private val access = ElasticsearchPayload.Access(SnapshotFields.ACCESS)
    private val string = scalar(QueryValueType.STRING)
    private val integer = scalar(QueryValueType.INTEGER)

    /** An index of three objects (`state`, `access`, `access_present`) and the fields given in each. */
    private fun stored(
        stateFields: String = "",
        accessFields: String = "",
        markers: String = "",
        owed: String = "",
        limit: Int = DEFAULT_TOTAL_FIELDS_LIMIT,
        provisional: Boolean = false,
    ): ElasticsearchIndexMapping = ElasticsearchIndexMapping.from(
        "orders",
        typeMappingOf(
            """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":{"fields":[$owed]}},"properties":{""" +
                """"state":{"type":"object","dynamic":false,"properties":{$stateFields}},""" +
                """"access":{"type":"object","properties":{$accessFields}},""" +
                """"access_present":{"type":"object","properties":{$markers}}}}""",
        ),
        provisional = provisional,
        fieldLimit = limit,
    )

    private fun schema(
        stateFields: Map<String, QueryValueSchema>,
        accessFields: Map<String, QueryValueSchema> = emptyMap(),
    ): LogicalQuerySchema =
        logical(SnapshotFields.STATE to objectValue(stateFields), SnapshotFields.ACCESS to objectValue(accessFields))

    private fun plan(schema: LogicalQuerySchema, stored: ElasticsearchIndexMapping): IndexStatePlan =
        ElasticsearchIndexStatePlanner.plan(schema, stored, listOf(state, access))

    /** Five fields of the state (an object per element and a prose sub-field among them), two access attributes. */
    private val wide = schema(
        mapOf("name" to string, "lines" to array(objectValue(mapOf("sku" to string))), "note" to prose()),
        mapOf("region" to string, "pages" to integer),
    )

    @Test
    fun `what every payload lacks is one request, and only the state's fields owe a rewrite`() {
        val plan = plan(wide, stored(owed = "\"state.old\""))

        plan.missing.assert().containsExactly(
            "state.name",
            "state.lines.sku",
            "state.lines",
            "state.note",
            "access.region",
            "access.pages",
        )
        plan.invalid.assert().isEmpty()
        plan.ready.assert().isFalse()
        plan.rewriting.assert().containsExactly("state.name", "state.lines.sku", "state.lines", "state.note")
        plan.owed.assert()
            .containsExactly("state.old", "state.name", "state.lines.sku", "state.lines", "state.note")

        val properties = checkNotNull(plan.mapping).path("properties")
        properties.properties().map { it.key }.assert().containsExactly("state", "access")
        val mapped = properties.path("state").path("properties")
        mapped.path("name").path("ignore_above").intValue().assert().isEqualTo(ElasticsearchSnapshotIndex.KEYWORD_LIMIT)
        mapped.path("lines").path("type").stringValue().assert().isEqualTo("nested")
        mapped.path("note").path("fields").path("text").path("type").stringValue().assert().isEqualTo("text")
        val attributes = properties.path("access").path("properties")
        attributes.path("region").path("type").stringValue().assert().isEqualTo("keyword")
        attributes.path("region").has("ignore_above").assert().isFalse()
        attributes.path("pages").path("type").stringValue().assert().isEqualTo("long")
    }

    @Test
    fun `a field mapped otherwise is named with both its kinds, and the fields beside it are still planned`() {
        val plan = plan(
            schema(
                mapOf(
                    "a" to integer,
                    "b" to string,
                    "value" to objectValue(mapOf("inner" to string)),
                    "single" to array(objectValue(mapOf("old" to string))),
                    "labels" to objectValue(additional = string),
                    "odd" to prose(),
                ),
                mapOf("pages" to integer),
            ),
            stored(
                stateFields = """"a":{"type":"keyword"},"value":{"type":"long"},""" +
                    """"single":{"properties":{"old":{"type":"keyword"}}},""" +
                    """"labels":{"properties":{"x":{"type":"keyword"}}},""" +
                    """"odd":{"type":"keyword","fields":{"text":{"type":"keyword"}}}""",
                accessFields = """"pages":{"type":"keyword"}""",
            ),
        )

        plan.invalid.assert().containsExactly(
            InvalidField("state.a", "keyword", "long"),
            InvalidField("state.value", "long", "object"),
            InvalidField("state.single", "object", "nested"),
            InvalidField("state.labels", "object", "flattened"),
            InvalidField("state.odd.text", "keyword", "text"),
            InvalidField("access.pages", "keyword", "long"),
        )
        plan.invalidPaths.assert().contains("state.a", "access.pages")
        plan.missing.assert().containsExactly("state.b")
        plan.ready.assert().isFalse()
        // The request names the missing field alone: one it cannot take would have it refused whole.
        val properties = checkNotNull(plan.mapping).path("properties")
        properties.properties().map { it.key }.assert().containsExactly("state")
        properties.path("state").path("properties").properties().map { it.key }.assert().containsExactly("b")
    }

    @Test
    fun `a plan is ready only when an existing index maps every field as declared`() {
        val schema = schema(mapOf("name" to string), mapOf("region" to string))
        val whole = """"name":{"type":"keyword"}"""
        val attribute = """"region":{"type":"keyword"}"""

        val ready = plan(schema, stored(whole, attribute, owed = "\"state.name\""))
        ready.ready.assert().isTrue()
        (ready.mapping == null).assert().isTrue()
        // What the index records as owed stays owed, though nothing is left to map.
        ready.owed.assert().containsExactly("state.name")
        ready.rewriting.assert().isEmpty()

        plan(schema, stored(whole, attribute, provisional = true)).ready.assert().isFalse()
        plan(schema, stored(whole)).ready.assert().isFalse()
        plan(schema, stored(""""name":{"type":"long"}""", attribute)).ready.assert().isFalse()
    }

    @Test
    fun `payloads that owe no rewrite leave what the index records as owed alone`() {
        val plan = ElasticsearchIndexStatePlanner.plan(wide, stored(owed = "\"state.old\""), listOf(access))

        plan.missing.assert().containsExactly("access.region", "access.pages")
        plan.rewriting.assert().isEmpty()
        plan.owed.assert().isEmpty()
    }

    @Test
    fun `the budget counts every object, nested list and text sub-field, and keeps the access markers free`() {
        // Three objects stand; name, lines, lines.sku, note, note.text, region and pages come; two markers may.
        val fits = plan(wide, stored(limit = 12)).budget
        fits.assert().isEqualTo(FieldBudget(limit = 12, stored = 3, planned = 7, reserved = 2))
        fits.total.assert().isEqualTo(12)
        fits.exceeded.assert().isFalse()
        plan(wide, stored(limit = 11)).budget.exceeded.assert().isTrue()

        // An object counts, though it is no missing field; a map is one field; a marker mapped takes no more room.
        val nested = plan(
            schema(
                mapOf(
                    "address" to objectValue(mapOf("geo" to objectValue(mapOf("lat" to integer)))),
                    "labels" to objectValue(additional = string),
                    "title" to prose(),
                ),
                mapOf("region" to string, "pages" to integer),
            ),
            stored(
                stateFields = """"title":{"type":"keyword"}""",
                accessFields = """"region":{"type":"keyword"},"pages":{"type":"long"}""",
                markers = """"region":{"type":"boolean"}""",
            ),
        )
        nested.missing.assert().containsExactly("state.address.geo.lat", "state.labels", "state.title.text")
        nested.budget.assert()
            .isEqualTo(FieldBudget(DEFAULT_TOTAL_FIELDS_LIMIT, stored = 7, planned = 5, reserved = 1))
    }

    @Test
    fun `a plan that adds nothing fits an index beyond its limit, and only access payloads keep markers free`() {
        val mapped = stored(
            stateFields = """"name":{"type":"keyword"}""",
            accessFields = """"region":{"type":"keyword"}""",
            limit = 1,
        )
        val nothing = plan(schema(mapOf("name" to string), mapOf("region" to string)), mapped).budget
        nothing.assert().isEqualTo(FieldBudget(limit = 1, stored = 5, planned = 0, reserved = 1))
        nothing.exceeded.assert().isFalse()

        ElasticsearchIndexStatePlanner.plan(wide, stored(), listOf(state)).budget.reserved.assert().isEqualTo(0)
    }

    @Test
    fun `an event index budget counts its stored fields, body fields and built-in access markers`() {
        val eventsMapping = ElasticsearchIndexMapping.from("events", ElasticsearchEventIndex.typeMapping())
        val eventSchema = logical(
            EventStreamFields.EVENTS to array(
                objectValue(
                    mapOf(EventFields.BODY to objectValue(mapOf("sku" to string, "note" to prose()))),
                ),
            ),
            EventStreamFields.ACCESS to objectValue(
                mapOf("owner" to string, "space" to string, "region" to string),
            ),
        )

        val eventPlan = ElasticsearchIndexStatePlanner.plan(
            eventSchema,
            eventsMapping,
            listOf(ElasticsearchPayload.EventBodies, ElasticsearchPayload.Access(EventStreamFields.ACCESS)),
        )

        eventPlan.missing.assert().containsExactly(
            "events.body.sku",
            "events.body.note",
            "access.owner",
            "access.space",
            "access.region",
        )
        eventPlan.budget.assert().isEqualTo(
            FieldBudget(
                limit = DEFAULT_TOTAL_FIELDS_LIMIT,
                stored = 22,
                planned = 6,
                reserved = 3,
            ),
        )
    }

    @Test
    fun `a refusal says what the index holds, what it would gain, and how to raise the limit`() {
        val marked = FieldBudget(limit = 1_000, stored = 25, planned = 980, reserved = 3)
        ElasticsearchFieldBudget.refusal("orders", marked).assert().contains(
            "[orders]",
            "holds 25 fields and would gain 980",
            "3 more are kept free for the access markers (access_present.<name>)",
            "1008 in all, where its index.mapping.total_fields.limit is 1000",
            "a map (flattened) counts as one",
            """PUT /orders/_settings {"index.mapping.total_fields.limit": 2000}""",
            "start the node again",
            "index template",
            "[${ElasticsearchIndices.concreteOf("orders")}]",
            """["orders*"]""",
        ).doesNotContain("schedules")
        // No marker to keep free, and a limit an operator raised before.
        val unmarked = FieldBudget(limit = 1_500, stored = 1_400, planned = 600, reserved = 0)
        ElasticsearchFieldBudget.refusal("orders", unmarked).assert()
            .contains("would gain 600, 2000 in all", """"index.mapping.total_fields.limit": 3000}""")
            .doesNotContain("access_present")
    }

    @Test
    fun `an index's fields are counted as Elasticsearch counts them`() {
        // The schedules among them take 9, whatever keys are scheduled under (#10752).
        ElasticsearchIndexMapping.from("s", ElasticsearchSnapshotIndex.typeMapping()).fieldCount.assert().isEqualTo(33)
        ElasticsearchIndexMapping.from("e", ElasticsearchEventIndex.typeMapping()).fieldCount.assert().isEqualTo(22)
        // An object, its value and the value's sub-field; a map; an alias; two runtime fields, a composite one of them.
        val mixed = typeMappingOf(
            """{"runtime":{"total":{"type":"double"},""" +
                """"parts":{"type":"composite","fields":{"a":{"type":"keyword"},"b":{"type":"long"}}}},""" +
                """"properties":{"o":{"properties":{"t":{"type":"keyword","fields":{"text":{"type":"text"}}}}},""" +
                """"m":{"type":"flattened"},"named":{"type":"alias","path":"o.t"}}}""",
        )
        ElasticsearchIndexMapping.from("m", mixed).fieldCount.assert().isEqualTo(7)
    }

    @Test
    fun `several indices behind a name have the room of the fullest and skip up-front budget refusal`() {
        fun index(name: String, limit: Int, vararg fields: String) = ElasticsearchIndexMapping.from(
            name,
            typeMappingOf(
                """{"properties":{"state":{"type":"object","properties":{""" +
                    """${fields.joinToString { """"$it":{"type":"keyword"}""" }}}}}}""",
            ),
            fieldLimit = limit,
        )
        val roomy = index("a", 100, "x", "y")
        val full = index("b", 3, "x", "z")

        val common = ElasticsearchIndexMapping.common("name", mapOf("a" to roomy, "b" to full))

        common.multiIndex.assert().isTrue()
        common.fieldLimit.assert().isEqualTo(3)
        common.fieldCount.assert().isEqualTo(3)
        // "z" is already in the fullest index (`b`) though absent from the intersection: do not falsely refuse up front.
        val budget = ElasticsearchIndexStatePlanner.plan(
            schema(mapOf("x" to string, "z" to string)),
            common,
            listOf(state),
        ).budget
        budget.multiIndex.assert().isTrue()
        budget.exceeded.assert().isFalse()
    }

    @Test
    fun `the limit is read with the index's other settings, the default where it declares none`(): Unit = runBlocking {
        val store = FakeMappingStore("""{"properties":{"state":{"type":"object"}}}""")
        val client = store.client()
        val resolver = ElasticsearchIndexMappingResolver(client)

        resolver.refresh("orders").fieldLimit.assert().isEqualTo(DEFAULT_TOTAL_FIELDS_LIMIT)
        store.fieldLimit = "2500"
        resolver.refresh("orders").fieldLimit.assert().isEqualTo(2_500)
        // A `long` in Elasticsearch: one beyond an Int is no limit, not the default.
        store.fieldLimit = Long.MAX_VALUE.toString()
        resolver.refresh("orders").fieldLimit.assert().isEqualTo(Int.MAX_VALUE)

        val indices = client.indices()
        verify(exactly = 3) {
            indices.getSettings(match<GetIndicesSettingsRequest> { ElasticsearchFieldBudget.SETTING in it.name() })
        }
    }
}
