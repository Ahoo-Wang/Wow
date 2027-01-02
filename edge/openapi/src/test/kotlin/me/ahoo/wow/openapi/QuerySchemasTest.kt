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

package me.ahoo.wow.openapi

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.PeriodFilter
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.openapi.OpenApiFixtures.MANIFEST
import me.ahoo.wow.openapi.OpenApiFixtures.kinds
import me.ahoo.wow.openapi.OpenApiFixtures.responses
import me.ahoo.wow.openapi.OpenApiFixtures.schema
import org.junit.jupiter.api.Test

/**
 * The precise query schemas (`Q-8`): discriminated `wow.QueryRequest` (`list`, `paged`, `cursor`, `single`, `count`,
 * `aggregate`), `wow.FilterExpression`, aggregation protocol types, `wow.QueryDescriptor` (including `#9162`
 * `excludedKeys`), required result fields, `wow.SystemEvent`, and per-aggregate event unions.
 */
class QuerySchemasTest {
    private val document = ManifestOpenApi.write(MANIFEST, OpenApiOptions.of(datasets = true))

    @Test
    fun `wow QueryRequest should discriminate the six query kinds and reject cross-kind members`() {
        @Suppress("UNCHECKED_CAST")
        val request = (document["components"] as Map<String, Map<String, Map<String, Any?>>>)
            .getValue("schemas").getValue(WowSchemas.QUERY_REQUEST)

        @Suppress("UNCHECKED_CAST")
        val discriminator = request["discriminator"] as Map<String, Any?>
        discriminator["propertyName"].assert().isEqualTo("kind")

        @Suppress("UNCHECKED_CAST")
        (discriminator["mapping"] as Map<String, String>).keys.assert()
            .containsExactly("list", "paged", "cursor", "single", "count", "aggregate")

        listOf(
            """{"kind":"list","filter":{"op":"match-all"},"projection":{"include":["state.item"]},"sort":[{"field":"version","direction":"desc"}],"limit":20}""",
            """{"kind":"list","limit":null}""",
            """{"kind":"paged","filter":{"op":"eq","field":"state.status","value":"OPEN"},"pagination":{"index":2,"size":50},"total":"exact"}""",
            """{"kind":"cursor","size":25,"cursor":"tok-1","sort":[{"field":"aggregateId","direction":"asc"}]}""",
            """{"kind":"cursor","size":null,"cursor":null}""",
            """{"kind":"single","filter":{"op":"aggregate-id","value":"c-1"}}""",
            """{"kind":"count","filter":{"op":"deletion","state":"active"},"limit":1000}""",
            """{"kind":"aggregate","metrics":[{"type":"count","alias":"total"}]}""",
        ).forEach { payload ->
            OpenApiChecks.validate(document, WowSchemas.QUERY_REQUEST, payload).assert()
                .describedAs(payload).isEmpty()
        }

        listOf(
            """{"kind":"count","pagination":{"index":1,"size":10}}""",
            """{"kind":"list","size":10}""",
            """{"kind":"single","limit":1}""",
            """{"kind":"cursor","total":"exact"}""",
            """{"kind":"paged","cursor":"tok"}""",
            """{"kind":"aggregate"}""",
            """{"kind":"aggregate","metrics":[]}""",
            """{"kind":"aggregate","metrics":[{"type":"count","alias":"total"}],"limit":null}""",
            """{"kind":"aggregate","metrics":[{"type":"count","alias":"total"}],"limit":0}""",
            """{"kind":"aggregate","metrics":[{"type":"count","alias":"total"}],"limit":${AggregationQuery.MAX_LIMIT + 1}}""",
            """{"kind":"list","limit":0}""",
            """{"kind":"paged","pagination":{"index":0,"size":10}}""",
            """{"kind":"unknown"}""",
        ).forEach { payload ->
            OpenApiChecks.validate(document, WowSchemas.QUERY_REQUEST, payload).assert()
                .describedAs(payload).isNotEmpty()
        }
    }

    @Test
    fun `wow FilterExpression should validate every operator family and reject malformed filters`() {
        listOf(
            """{"op":"match-all"}""",
            """{"op":"match-none"}""",
            """{"op":"id","value":"c-1"}""",
            """{"op":"ids","values":["c-1","c-2"]}""",
            """{"op":"aggregate-id","value":"c-1"}""",
            """{"op":"aggregate-ids","values":["c-1"]}""",
            """{"op":"tenant-id","value":"t-1"}""",
            """{"op":"owner-id","value":"o-1"}""",
            """{"op":"space-id","value":"s-1"}""",
            """{"op":"and","operands":[{"op":"eq","field":"state.a","value":null},{"op":"ne","field":"state.b","value":true}]}""",
            """{"op":"or","operands":[{"op":"gt","field":"version","value":1},{"op":"lte","field":"version","value":10}]}""",
            """{"op":"nor","operands":[{"op":"contains","field":"state.note","value":"x","stringComparison":"case-insensitive"}]}""",
            """{"op":"in","field":"state.status","values":["A","B"]}""",
            """{"op":"between","field":"version","lowerBound":1,"upperBound":5}""",
            """{"op":"is-null","field":"state.note"}""",
            """{"op":"exists","field":"state.note"}""",
            """{"op":"deletion","state":"all"}""",
            """{"op":"element-match","field":"state.items","predicate":{"op":"eq","field":"sku","value":"s1"}}""",
            """{"op":"search","query":"milk","fields":["state.name"],"mode":"phrase"}""",
            """{"op":"period","field":"lastEventTime","unit":"day","offset":0,"timeZone":"Asia/Shanghai"}""",
            """{"op":"period","field":"lastEventTime","unit":"week"}""",
            """{"op":"before-today","field":"lastEventTime","time":"09:00"}""",
            """{"op":"recent-days","field":"lastEventTime","days":7}""",
            """{"op":"before-now","field":"lastEventTime"}""",
            """{"op":"after-now","field":"lastEventTime","offset":"-PT30M","timeZone":"UTC"}""",
            """{"op":"expression","expression":{"type":"date-diff","from":"firstEventTime","to":"lastEventTime","unit":"hour"},"comparison":"gte","value":1.5}""",
        ).forEach { filter ->
            OpenApiChecks.validate(document, QueryRequestSchemas.FILTER_EXPRESSION, filter).assert()
                .describedAs(filter).isEmpty()
        }

        listOf(
            """{"op":"eq","field":"state.a"}""",
            """{"op":"eq","field":"state.a","value":{"nested":1}}""",
            """{"op":"gt","field":"version","value":null}""",
            """{"op":"and","operands":[]}""",
            """{"op":"in","field":"state.status","values":[]}""",
            """{"op":"recent-days","field":"lastEventTime","days":0}""",
            """{"op":"period","field":"lastEventTime","unit":"day","offset":${PeriodFilter.MAX_OFFSET + 1}}""",
            """{"op":"period","field":"lastEventTime","unit":"day","offset":${-PeriodFilter.MAX_OFFSET - 1}}""",
            """{"op":"today","field":"lastEventTime"}""",
            """{"op":"match-all","extra":1}""",
            """{"op":"nope"}""",
        ).forEach { filter ->
            OpenApiChecks.validate(document, QueryRequestSchemas.FILTER_EXPRESSION, filter).assert()
                .describedAs(filter).isNotEmpty()
        }
    }

    @Test
    fun `aggregation request schemas should cover groups, metrics, expressions, windows and having`() {
        val full = """{
            "kind":"aggregate",
            "filter":{"op":"match-all"},
            "elements":[{"path":"state.items","filter":{"op":"gt","field":"qty","value":0}}],
            "groupBy":[
                {"type":"terms","field":"state.status","alias":"status","missingKey":"none","scope":"root"},
                {"type":"terms","expression":{"type":"binary","operator":"add","left":{"field":"price"},"right":{"type":"constant","value":1}},"alias":"bucket"},
                {"type":"histogram","field":"price","interval":10,"alias":"priceBin"},
                {"type":"date-histogram","field":"lastEventTime","unit":"day","alias":"day","timeZone":"UTC","dense":true},
                {"type":"date-part","field":"lastEventTime","part":"day-of-week","alias":"dow"}
            ],
            "metrics":[
                {"type":"count","alias":"n"},
                {"type":"numeric","function":"sum","expression":{"type":"field","field":"price"},"alias":"revenue","filter":{"op":"gt","field":"price","value":0}},
                {"type":"any","field":"sku","alias":"sampleSku"},
                {"type":"distinct-count","expression":{"field":"sku"},"alias":"skus"},
                {"type":"percentile","expression":{"field":"price"},"percentile":95,"alias":"p95"},
                {"type":"first","field":"sku","orderBy":"lastEventTime","alias":"firstSku"},
                {"type":"last","field":"sku","alias":"lastSku"},
                {"type":"derived","alias":"share","expression":{"type":"binary","operator":"divide","left":{"type":"metric-ref","metric":"revenue"},"right":{"type":"total","metric":"revenue","within":["status"]}}},
                {"type":"derived","alias":"running","expression":{"type":"running","metric":"revenue","order":{"field":"day","direction":"asc"},"frame":7,"function":"avg"}},
                {"type":"derived","alias":"prev","expression":{"type":"previous","metric":"revenue","along":"day","shift":1,"period":"week"}},
                {"type":"derived","alias":"rk","expression":{"type":"rank","metric":"revenue","direction":"desc"}}
            ],
            "sort":[{"field":"revenue","direction":"desc"}],
            "limit":50,
            "having":{"type":"and","operands":[
                {"type":"condition","metric":"n","operator":"gte","value":1},
                {"type":"between","metric":"revenue","lower":10,"upper":1000},
                {"type":"in","metric":"rk","values":[1,2,3]},
                {"type":"is-null","metric":"prev","negated":true}
            ]}
        }"""
        OpenApiChecks.validate(document, WowSchemas.QUERY_REQUEST, full).assert().isEmpty()

        listOf(
            """{"type":"terms","alias":"bad"}""",
            """{"type":"terms","field":"a","expression":{"field":"a"},"alias":"both"}""",
            """{"type":"histogram","field":"a","interval":0,"alias":"bad"}""",
        ).forEach { group ->
            OpenApiChecks.validate(document, AggregationSchemas.AGGREGATION_GROUP, group).assert()
                .describedAs(group).isNotEmpty()
        }
        OpenApiChecks.validate(
            document,
            AggregationSchemas.AGGREGATION_METRIC,
            """{"type":"percentile","expression":{"field":"a"},"percentile":100,"alias":"p"}""",
        ).assert().isNotEmpty()
    }

    @Test
    fun `OpenAPI query request bounds match query-api constants and enforce window limits (#9832)`() {
        @Suppress("UNCHECKED_CAST")
        val schemas = (document["components"] as Map<String, Map<String, Map<String, Any?>>>).getValue("schemas")

        @Suppress("UNCHECKED_CAST")
        val aggProps = schemas.getValue(QueryRequestSchemas.AGGREGATION_QUERY_REQUEST)["properties"]
            as Map<String, Map<String, Any?>>
        aggProps.getValue("elements")["maxItems"].assert().isEqualTo(AggregationQuery.MAX_ELEMENTS)
        aggProps.getValue("groupBy")["maxItems"].assert().isEqualTo(AggregationQuery.MAX_GROUPS)
        aggProps.getValue("metrics")["maxItems"].assert().isEqualTo(AggregationQuery.MAX_METRICS)
        aggProps.getValue("sort")["maxItems"].assert().isEqualTo(Sort.MAX_FIELDS)
        aggProps.getValue("limit")["maximum"].assert().isEqualTo(AggregationQuery.MAX_LIMIT)

        schemas.getValue(AggregationSchemas.AGGREGATION_EXPRESSION)["description"].toString().assert().contains(
            "${AggregationQuery.MAX_EXPRESSION_DEPTH} levels deep",
            "${AggregationQuery.MAX_EXPRESSION_NODES} nodes",
        )
        schemas.getValue(AggregationSchemas.DERIVED_EXPRESSION)["description"].toString().assert().contains(
            "${AggregationQuery.MAX_EXPRESSION_DEPTH} levels deep",
            "${AggregationQuery.MAX_EXPRESSION_NODES} nodes",
            "${DerivedExpression.MAX_WINDOWS} windows",
        )

        val maxFrame = DerivedExpression.MAX_FRAME
        val maxShift = DerivedExpression.MAX_SHIFT
        OpenApiChecks.validate(
            document,
            AggregationSchemas.DERIVED_EXPRESSION,
            """{"type":"running","metric":"revenue","order":{"field":"day","direction":"asc"},"frame":$maxFrame}""",
        ).assert().isEmpty()
        val overFrame = maxFrame + 1
        OpenApiChecks.validate(
            document,
            AggregationSchemas.DERIVED_EXPRESSION,
            """{"type":"running","metric":"revenue","order":{"field":"day","direction":"asc"},"frame":$overFrame}""",
        ).assert().isNotEmpty()
        OpenApiChecks.validate(
            document,
            AggregationSchemas.DERIVED_EXPRESSION,
            """{"type":"previous","metric":"revenue","along":"day","shift":$maxShift}""",
        ).assert().isEmpty()
        OpenApiChecks.validate(
            document,
            AggregationSchemas.DERIVED_EXPRESSION,
            """{"type":"previous","metric":"revenue","along":"day","shift":${maxShift + 1}}""",
        ).assert().isNotEmpty()
    }

    @Test
    fun `wow QueryDescriptor should describe every descriptor section, excludedKeys and open vocabularies`() {
        OpenApiChecks.validate(document, WowSchemas.QUERY_DESCRIPTOR, SAMPLE_DESCRIPTOR).assert().isEmpty()

        // hidesGroups is left out unless a dataset policy hides small groups, and then it is a boolean (#10806).
        listOf(""""hidesGroups":true""" to true, """"hidesGroups":"yes"""" to false).forEach { (member, valid) ->
            OpenApiChecks.validate(
                document,
                WowSchemas.QUERY_DESCRIPTOR,
                SAMPLE_DESCRIPTOR.replace(""""rootGroups":true""", """"rootGroups":true,$member"""),
            ).isEmpty().assert().describedAs(member).isEqualTo(valid)
        }
        // excludedKeys must be string[][] (per {key} slot, #9162).
        OpenApiChecks.validate(
            document,
            WowSchemas.QUERY_DESCRIPTOR,
            SAMPLE_DESCRIPTOR.replace("""[["color"]]""", """["color"]"""),
        ).assert().isNotEmpty()
        // money semantic cannot set both currency and currencyField.
        OpenApiChecks.validate(
            document,
            WowSchemas.QUERY_DESCRIPTOR,
            SAMPLE_DESCRIPTOR.replace(""""currency":"CNY"""", """"currency":"CNY","currencyField":"cur""""),
        ).assert().isNotEmpty()
        // reference semantic cannot mix fixed and field-based names.
        OpenApiChecks.validate(
            document,
            WowSchemas.QUERY_DESCRIPTOR,
            SAMPLE_DESCRIPTOR.replace(""""aggregateName":"customer"""", """"aggregateNameField":"agg""""),
        ).assert().isNotEmpty()
        // sensitivity requires aggregationFilterable.
        OpenApiChecks.validate(
            document,
            WowSchemas.QUERY_DESCRIPTOR,
            SAMPLE_DESCRIPTOR.replace(
                """"sensitivity":{"level":"confidential","comparable":false,"aggregationFilterable":false}""",
                """"sensitivity":{"level":"confidential","comparable":false}""",
            ),
        ).assert().isNotEmpty()
    }

    @Test
    fun `query result schemas should require every wire field and system events should match their union`() {
        OpenApiChecks.validate(document, WowSchemas.PAGED_LIST, """{"total":null,"exact":false,"list":[]}""")
            .assert().isEmpty()
        OpenApiChecks.validate(document, WowSchemas.PAGED_LIST, """{"list":[]}""").assert().isNotEmpty()
        OpenApiChecks.validate(document, WowSchemas.CURSOR_PAGE, """{"list":[],"nextCursor":null}""")
            .assert().isEmpty()
        OpenApiChecks.validate(document, WowSchemas.CURSOR_PAGE, """{"list":[]}""").assert().isNotEmpty()
        OpenApiChecks.validate(document, WowSchemas.COUNT_RESULT, """{"count":3,"exact":true}""").assert().isEmpty()
        OpenApiChecks.validate(document, WowSchemas.COUNT_RESULT, """{"count":3}""").assert().isNotEmpty()

        listOf(
            """{"name":"wow.lifecycle.AggregateDeleted","revision":1,"body":{}}""",
            """{"name":"wow.lifecycle.AggregateRestored","revision":1,"body":{}}""",
            """{"name":"wow.lifecycle.OwnerTransferred","revision":1,"body":{"ownerId":"u-1"}}""",
            """{"name":"wow.lifecycle.SpaceTransferred","revision":1,"body":{"spaceId":"s-1"}}""",
            """{"name":"wow.schedule.ScheduleSet","revision":1,"body":{"key":"k","rule":{"type":"at"},"target":{"type":{"context":"shop","name":"cart"},"tenantId":"t","id":"c-1"},"commandType":"shop.cart.PutItem","command":null}}""",
            """{"name":"wow.schedule.ScheduleCancelled","revision":1,"body":{"key":"k"}}""",
        ).forEach { event ->
            OpenApiChecks.validate(document, WowSchemas.SYSTEM_EVENT, event).assert().describedAs(event).isEmpty()
        }
        OpenApiChecks.validate(
            document,
            WowSchemas.SYSTEM_EVENT,
            """{"name":"wow.lifecycle.OwnerTransferred","revision":1,"body":{}}""",
        ).assert().isNotEmpty()
    }

    @Test
    fun `an aggregate's event stream and state trace should refine events with its domain events and system events`() {
        val (written, streamSchema, traceSchema) = eventUnionSchemas()
        val streamJson = """{"aggregateId":"c-1","tenantId":"t","version":1,"commitTime":1,"commandId":"cmd",
            "requestId":"req","commandType":"shop.cart.PutItem","ownerId":null,"spaceId":null,"operator":null,
            "access":null,"events":[
                {"name":"shop.cart.ItemAdded","revision":1,"body":{}},
                {"name":"shop.cart.ItemPut","revision":1,"body":{}},
                {"name":"shop.cart.CartOpened","revision":1,"body":{}},
                {"name":"wow.lifecycle.AggregateDeleted","revision":1,"body":{}}
            ]}"""
        validateInline(written, streamSchema, streamJson).assert().isEmpty()
        validateInline(written, streamSchema, streamJson.replace("shop.cart.CartOpened", "shop.cart.Unknown"))
            .assert().isNotEmpty()
        val traceJson = """{"ref":{"type":{"context":"shop","name":"cart"},"tenantId":"t","id":"c-1"},
            "commits":[{"aggregateId":"c-1","tenantId":"t","version":1,"commitTime":1,"commandId":"cmd",
                "requestId":"req","commandType":"shop.cart.PutItem","ownerId":null,"spaceId":null,"operator":null,
                "access":{"owner":null,"space":null},"deleted":false,"state":{},
                "events":[{"name":"shop.cart.ItemAdded","revision":1,"body":{}}]}],
            "next":null}"""
        validateInline(written, traceSchema, traceJson).assert().isEmpty()
    }

    @Test
    fun `event unions should allow unknown names and newer revisions with null body while keeping known events strict`() {
        val (written, streamSchema, traceSchema) = eventUnionSchemas()
        val rollingStreamJson = """{"aggregateId":"c-1","tenantId":"t","version":2,"commitTime":2,"commandId":"cmd",
            "requestId":"req","commandType":"shop.cart.PutItem","ownerId":null,"spaceId":null,"operator":null,
            "access":null,"events":[
                {"name":"shop.cart.ItemAdded","revision":1,"body":{}},
                {"name":"shop.cart.AddedOnNewerNode","revision":1,"body":null},
                {"name":"shop.cart.ItemAdded","revision":2,"body":null},
                {"name":"wow.lifecycle.OwnerTransferred","revision":1,"body":{"ownerId":"u-1"}}
            ]}"""
        validateInline(written, streamSchema, rollingStreamJson).assert().isEmpty()
        // Reject: newer revision with non-null body, known domain event at known revision with null body,
        // and known system event with null body.
        listOf(
            rollingStreamJson.replace(
                """{"name":"shop.cart.ItemAdded","revision":2,"body":null}""",
                """{"name":"shop.cart.ItemAdded","revision":2,"body":{}}""",
            ),
            rollingStreamJson.replace(
                """{"name":"shop.cart.ItemAdded","revision":1,"body":{}}""",
                """{"name":"shop.cart.ItemAdded","revision":1,"body":null}""",
            ),
            rollingStreamJson.replace(
                """{"name":"wow.lifecycle.OwnerTransferred","revision":1,"body":{"ownerId":"u-1"}}""",
                """{"name":"wow.lifecycle.OwnerTransferred","revision":1,"body":null}""",
            ),
        ).forEach { invalid ->
            validateInline(written, streamSchema, invalid).assert().describedAs(invalid).isNotEmpty()
        }

        val traceJson = """{"ref":{"type":{"context":"shop","name":"cart"},"tenantId":"t","id":"c-1"},
            "commits":[{"aggregateId":"c-1","tenantId":"t","version":1,"commitTime":1,"commandId":"cmd",
                "requestId":"req","commandType":"shop.cart.PutItem","ownerId":null,"spaceId":null,"operator":null,
                "access":{"owner":null,"space":null},"deleted":false,"state":{},
                "events":[
                    {"name":"shop.cart.ItemAdded","revision":1,"body":{}},
                    {"name":"shop.cart.AddedOnNewerNode","revision":1,"body":null},
                    {"name":"shop.cart.ItemAdded","revision":2,"body":null},
                    {"name":"wow.schedule.ScheduleCancelled","revision":1,"body":{"key":"k"}}
                ]}],
            "next":null}"""
        validateInline(written, traceSchema, traceJson).assert().isEmpty()
        listOf(
            traceJson.replace(
                """{"name":"shop.cart.ItemAdded","revision":2,"body":null}""",
                """{"name":"shop.cart.ItemAdded","revision":2,"body":{}}""",
            ),
            traceJson.replace(
                """{"name":"shop.cart.ItemAdded","revision":1,"body":{}}""",
                """{"name":"shop.cart.ItemAdded","revision":1,"body":null}""",
            ),
            traceJson.replace(
                """{"name":"wow.schedule.ScheduleCancelled","revision":1,"body":{"key":"k"}}""",
                """{"name":"wow.schedule.ScheduleCancelled","revision":1,"body":null}""",
            ),
        ).forEach { invalid ->
            validateInline(written, traceSchema, invalid).assert().describedAs(invalid).isNotEmpty()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun eventUnionSchemas(): Triple<Map<String, Any?>, Map<String, Any?>, Map<String, Any?>> {
        val withEvents = MANIFEST.copyWith(
            contexts = MANIFEST.contexts.map { context ->
                context.copyWith(
                    aggregates = context.aggregates.map { aggregate ->
                        if (aggregate.name != "cart") return@map aggregate
                        aggregate.copyWith(
                            events = listOf(
                                EventManifest(
                                    name = "ItemAdded",
                                    aliases = listOf("ItemPut"),
                                    schema = Manifest.schemaRef("sample.Item"),
                                    description = "An item was added.",
                                ),
                                EventManifest(name = "CartOpened", schema = Manifest.schemaRef("sample.Open")),
                            ),
                        )
                    },
                )
            },
        )
        val written = ManifestOpenApi.write(withEvents)
        OpenApiChecks.check(written)
        val paths = written["paths"] as Map<String, Map<String, Map<String, Any?>>>
        val streamSchema = kinds(paths.getValue("/shop/cart/events/query").getValue("post"))[3] as Map<String, Any?>
        val traceSchema = schema(responses(paths.getValue("/shop/cart/{id}/state/trace").getValue("get"))["200"])
            as Map<String, Any?>
        return Triple(written, streamSchema, traceSchema)
    }

    @Suppress("UNCHECKED_CAST")
    private fun validateInline(
        document: Map<String, Any?>,
        inline: Map<String, Any?>,
        instance: String,
    ): List<String> {
        val components = document["components"] as Map<String, Any?>
        val schemas = components["schemas"] as Map<String, Any?>
        val wrapped = document + ("components" to (components + ("schemas" to (schemas + ("__probe__" to inline)))))
        return OpenApiChecks.validate(wrapped, "__probe__", instance)
    }

    private companion object {
        const val SAMPLE_DESCRIPTOR = """{
            "model":"snapshot",
            "version":"sha256:abc",
            "timeZone":"UTC",
            "record":{
                "identity":"aggregateId",
                "paging":["list","paged","cursor"],
                "defaultScope":"active",
                "rootOperators":["match-all","id","aggregate-id","expression"],
                "search":{"modes":["terms","phrase"],"fields":["state.name"]},
                "stream":{"resumable":true}
            },
            "limits":{
                "maxListSize":1000,
                "defaultListSize":100,
                "maxPageSize":100,
                "maxPageWindow":10000,
                "maxFilterNodes":64,
                "maxFilterValues":100,
                "maxSortFields":32,
                "aggregation":{"maxGroups":32,"maxMetrics":64,"maxElements":5,"maxLimit":10000,"maxExpressionDepth":8,"maxExpressionNodes":256,"maxResidualGroups":null}
            },
            "analysis":{
                "metrics":["count","numeric","any","distinct-count","percentile","derived","first","last"],
                "approximate":["percentile"],
                "expressions":true,
                "having":{"metrics":["count","numeric"]},
                "sort":{"groups":true,"metrics":true},
                "dense":true,
                "dateUnits":["day","month"],
                "dateParts":["day-of-week"],
                "dateDiffUnits":["hour","day"],
                "firstLastOrderBy":"lastEventTime",
                "windows":["total","running","previous","rank"],
                "rootGroups":true
            },
            "fields":[
                {"path":"aggregateId","role":"identity","types":["string"],"kind":"scalar","nullable":false,"project":true,"filter":{"operators":["eq","in"]},"sort":{"paged":true,"cursor":true,"indexed":true},"aliases":[]},
                {"path":"state.total","types":["decimal"],"kind":"scalar","nullable":false,"semantic":{"type":"money","currency":"CNY","scale":2},"title":"Total","description":"Order total","project":true,"filter":{"operators":["eq","gt"]},"sort":{"paged":true,"cursor":false},"aggregate":{"groups":["histogram"],"missingKey":false,"functions":["sum","avg"],"distinctCount":false,"percentile":true,"any":true,"firstLast":true,"expressionInput":true,"inMetricFilter":true},"deprecated":{"message":"Use state.grandTotal"},"aliases":["state.amount"]},
                {"path":"state.createdDate","types":["string"],"kind":"scalar","nullable":false,"semantic":{"type":"temporal-date"},"project":true,"filter":{"operators":["period"]},"sort":{"paged":true,"cursor":false},"aliases":[]},
                {"path":"state.createdAt","types":["integer"],"kind":"scalar","nullable":false,"semantic":{"type":"temporal-epoch","timeUnit":"milliseconds"},"project":true,"filter":{"operators":["recent-days"]},"sort":{"paged":true,"cursor":false},"aliases":[]},
                {"path":"state.labelDate","types":["string"],"kind":"scalar","nullable":true,"semantic":{"type":"temporal-formatted","pattern":"yyyy-MM-dd"},"project":true,"filter":{"operators":["eq"]},"sort":{"paged":true,"cursor":false},"aliases":[]},
                {"path":"state.rate","types":["decimal"],"kind":"scalar","nullable":false,"semantic":{"type":"decimal","scale":4},"project":true,"filter":{"operators":["eq"]},"sort":{"paged":true,"cursor":false},"aliases":[]},
                {"path":"state.ttl","types":["integer"],"kind":"scalar","nullable":false,"semantic":{"type":"duration","timeUnit":"seconds"},"project":true,"filter":{"operators":["gt"]},"sort":{"paged":true,"cursor":false},"aliases":[]},
                {"path":"state.customerId","types":["string"],"kind":"scalar","nullable":false,"semantic":{"type":"reference","contextName":"crm","aggregateName":"customer"},"project":true,"filter":{"operators":["eq"]},"sort":{"paged":true,"cursor":false},"aliases":[]},
                {"path":"state.secret","types":["string"],"kind":"scalar","nullable":true,"sensitivity":{"level":"confidential","comparable":false,"aggregationFilterable":false},"enum":[{"value":"A","description":"Alpha"}],"project":true,"filter":{"operators":[]},"sort":{"paged":false,"cursor":false},"aliases":[]},
                {"path":"state.future","types":["geo"],"kind":"scalar","nullable":true,"semantic":{"type":"geo-point","srid":4326},"project":true,"filter":{"operators":["future-op"]},"sort":{"paged":false,"cursor":false},"aliases":[]}
            ],
            "elements":[{"path":"state.items","filter":true,"aggregate":true,"search":{"modes":["terms"],"fields":["state.items.name"]}}],
            "dynamic":[{"pattern":"state.attributes.{key}","types":["string"],"kind":"scalar","nullable":true,"sensitivity":{"level":"display","comparable":true,"aggregationFilterable":false,"aggregatable":false,"mask":"full"},"filter":{"operators":["eq"]},"sort":{"paged":true,"cursor":false},"excludedKeys":[["color"]]}],
            "constraints":[{"type":"cursor-unique-sort","appended":"aggregateId","fields":["tenantId","aggregateId"]},{"type":"future-constraint"}]
        }"""
    }
}
