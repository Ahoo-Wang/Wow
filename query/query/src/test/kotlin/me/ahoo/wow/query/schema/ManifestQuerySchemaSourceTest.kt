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

package me.ahoo.wow.query.schema

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.FilterOperator
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.PeriodFilter
import me.ahoo.wow.api.query.PeriodUnit
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.RecentDaysFilter
import me.ahoo.wow.api.query.annotation.QueryDuration
import me.ahoo.wow.api.query.annotation.QueryTemporal
import me.ahoo.wow.api.query.annotation.SensitiveValue
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.admission.QueryBudget
import me.ahoo.wow.query.schema.ManifestFixtures.ITEM_STATE_DEFS
import me.ahoo.wow.query.schema.ManifestFixtures.ORDER
import me.ahoo.wow.query.schema.ManifestFixtures.REDACT
import me.ahoo.wow.query.schema.ManifestFixtures.SEMANTIC_MAPS_DEFS
import me.ahoo.wow.query.schema.ManifestFixtures.SEMANTIC_MAPS_STATE
import me.ahoo.wow.query.schema.ManifestFixtures.STRATEGIES
import me.ahoo.wow.query.schema.ManifestFixtures.manifest
import me.ahoo.wow.query.schema.ManifestFixtures.orderSchema
import me.ahoo.wow.query.schema.ManifestFixtures.schemaOf
import me.ahoo.wow.query.schema.ManifestFixtures.stateManifest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.TimeUnit

class ManifestQuerySchemaSourceTest {
    private fun QueryModelSchema.value(path: String): QueryValueSchema = checkNotNull(field(QueryField(path))) {
        "No field [$path]."
    }.value

    @Test
    fun `the state schema and the system fields make the snapshot model`() {
        runTest {
            val schema = orderSchema()
            schema.model.assert().isEqualTo(QueryModel.SNAPSHOT)
            listOf("tenantId", "aggregateId", "version", "ownerId", "spaceId", "deleted", "access").forEach {
                schema.field(QueryField(it)).assert().isNotNull()
            }
            schema.value("state").kind.assert().isEqualTo(QueryValueKind.OBJECT)
            schema.value("state").nullable.assert().isFalse()
            schema.value("state.address.city").valueTypes.assert().containsExactly(QueryValueType.STRING)
            schema.value("state.address").required.assert().isTrue()
            schema.value("state.shipping").nullable.assert().isTrue()
            schema.value("state.shipping").required.assert().isFalse()
            schema.value("state.placedAt").semanticType.assert().isEqualTo(Temporal.Date)
            schema.value("state.lines").kind.assert().isEqualTo(QueryValueKind.ARRAY)
            schema.value("state.lines.sku").valueTypes.assert().containsExactly(QueryValueType.STRING)
        }
    }

    @Test
    fun `the Manifest types each access attribute, a multiple one as an array, and no other is a field`() {
        runTest {
            val access = listOf(
                AccessAttributeManifest("department", AccessAttributeManifest.Type.STRING),
                AccessAttributeManifest("sharedWith", AccessAttributeManifest.Type.STRING, multiple = true),
                AccessAttributeManifest("level", AccessAttributeManifest.Type.INTEGER),
                AccessAttributeManifest("published", AccessAttributeManifest.Type.BOOLEAN),
            )
            val schema = schemaOf(ManifestQuerySchemaSource(manifest(access = access), STRATEGIES))
            schema.value("access.department").valueTypes.assert().containsExactly(QueryValueType.STRING)
            schema.value("access.department").nullable.assert().isTrue()
            schema.value("access.department").cardinality.assert().isEqualTo(QueryCardinality.SINGLE)
            schema.value("access.sharedWith").kind.assert().isEqualTo(QueryValueKind.ARRAY)
            schema.value("access.sharedWith").items!!.valueTypes.assert().containsExactly(QueryValueType.STRING)
            schema.value("access.sharedWith").cardinality.assert().isEqualTo(QueryCardinality.MANY)
            schema.value("access.level").valueTypes.assert().containsExactly(QueryValueType.INTEGER)
            schema.value("access.published").valueTypes.assert().containsExactly(QueryValueType.BOOLEAN)
            schema.field(QueryField("access.region")).assert().isNull()
            orderSchema().field(QueryField("access.department")).assert().isNull()
        }
    }

    @Test
    fun `a schedule rule's instant and delay mean what ScheduleRule declares them to`() {
        runTest {
            val schema = orderSchema()
            // The profile declares the schedules field by hand: it holds the semantics ScheduleRule's annotations say.
            val at = checkNotNull(
                ScheduleRule.At::class.java.getMethod("getEpochMillis").getAnnotation(QueryTemporal::class.java),
            ) { "ScheduleRule.At.epochMillis declares no @QueryTemporal." }
            val after = checkNotNull(
                ScheduleRule.After::class.java.getMethod("getMillis").getAnnotation(QueryDuration::class.java),
            ) { "ScheduleRule.After.millis declares no @QueryDuration." }
            at.pattern.assert().isEmpty()
            schema.value("schedules.k1.epochMillis").semanticType.assert().isEqualTo(Temporal.Epoch(at.unit))
            schema.value("schedules.k1.millis").semanticType.assert().isEqualTo(TimeSpan(after.unit))
            val descriptor = schema.describe(QueryBudget.HTTP_DEFAULT, defaultListSize = null)
            val relative = listOf(FilterOperator.PERIOD, FilterOperator.RECENT_DAYS)
            descriptor.dynamic.single { it.pattern == "schedules.{key}.epochMillis" }.run {
                semantic.assert().isEqualTo(Temporal.Epoch(TimeUnit.MILLISECONDS))
                filter.operators.assert().containsAll(relative)
            }
            descriptor.dynamic.single { it.pattern == "schedules.{key}.millis" }.run {
                semantic.assert().isEqualTo(TimeSpan(TimeUnit.MILLISECONDS))
                filter.operators.assert().doesNotContainAnyElementsOf(relative)
            }
            val due = QueryField("schedules.k1.epochMillis")
            listOf(PeriodFilter(due, PeriodUnit.DAY), RecentDaysFilter(due, 7)).forEach { filter ->
                // Admitted, or admission throws.
                QueryAdmission.Trusted.list(ListQuery(filter, limit = 1), schema)
            }
        }
    }

    @Test
    fun `x-wow-temporal maps to an epoch or a formatted temporal`() {
        runTest {
            val schema = orderSchema()
            schema.value("state.createdAt").semanticType.assert().isEqualTo(Temporal.Epoch(TimeUnit.SECONDS))
            schema.value("state.shippedAt").semanticType.assert().isEqualTo(Temporal.Formatted("yyyy-MM-dd HH:mm:ss"))
            schema.value("state.shippedAt").nullable.assert().isTrue()
        }
    }

    @Test
    fun `x-wow-temporal holds on a nullable time in list elements and map values alike`() {
        runTest {
            // A map value is addressed by a concrete key; the descriptor lists the key's fields as `{key}` patterns.
            val items = mapOf(
                "ItemListState" to listOf("state.items"),
                "ItemMapState" to listOf("state.itemsById.k1"),
                "ItemListAndMapState" to listOf("state.items", "state.itemsById.k1"),
                "TwoItemListsState" to listOf("state.first", "state.second"),
            )
            ITEM_STATE_DEFS.keys.map { it.substringAfterLast('.') }.assert()
                .containsExactlyInAnyOrderElementsOf(items.keys)
            ITEM_STATE_DEFS.forEach { (state, defs) ->
                val schema = schemaOf(ManifestQuerySchemaSource(manifest(defs, state)))
                val descriptor = schema.describe(QueryBudget.HTTP_DEFAULT, defaultListSize = null)
                items.getValue(state.substringAfterLast('.')).forEach { item ->
                    schema.value("$item.endDate").run {
                        kind.assert().isEqualTo(QueryValueKind.SCALAR)
                        valueTypes.assert().containsExactly(QueryValueType.INTEGER)
                        nullable.assert().isTrue()
                        semanticType.assert().isEqualTo(Temporal.Epoch(TimeUnit.MILLISECONDS))
                    }
                    schema.value("$item.startDate").run {
                        nullable.assert().isFalse()
                        semanticType.assert().isEqualTo(Temporal.Epoch(TimeUnit.MILLISECONDS))
                    }
                    schema.value("$item.type").enumValues?.map { it.stringValue() }.assert().containsExactly("A", "B")
                    listOf("endDate", "startDate").forEach { time ->
                        // A list element's field is reached through its element scope, a map value's directly.
                        val scope = schema.field(QueryField("$item.$time"))?.elementAncestors?.lastOrNull()?.path
                        val field = QueryField(if (scope == null) "$item.$time" else time)
                        listOf(PeriodFilter(field, PeriodUnit.DAY), RecentDaysFilter(field, 7)).forEach { predicate ->
                            val filter = scope?.let { ElementMatchFilter(QueryField(it), predicate) } ?: predicate
                            // Admitted, or admission throws.
                            QueryAdmission.Trusted.list(ListQuery(filter, limit = 1), schema)
                        }
                        // A list element's field and a map value's pattern describe the time alike.
                        val path = "$item.$time".replace(".k1.", ".{key}.")
                        val (nullable, semantic, operators) = descriptor.fields.singleOrNull { it.path == path }
                            ?.run { Triple(nullable, semantic, filter.operators) }
                            ?: descriptor.dynamic.single { it.pattern == path }
                                .run { Triple(nullable, semantic, filter.operators) }
                        nullable.assert().isEqualTo(time == "endDate")
                        semantic.assert().isEqualTo(Temporal.Epoch(TimeUnit.MILLISECONDS))
                        operators.assert().contains(FilterOperator.PERIOD, FilterOperator.RECENT_DAYS)
                    }
                }
            }
        }
    }

    @Test
    fun `a semantic type declared on a map reaches its values`() {
        runTest {
            val schema = schemaOf(ManifestQuerySchemaSource(manifest(SEMANTIC_MAPS_DEFS, SEMANTIC_MAPS_STATE)))
            val descriptor = schema.describe(QueryBudget.HTTP_DEFAULT, defaultListSize = null)
            val epoch = Temporal.Epoch(TimeUnit.MILLISECONDS)
            val seconds = TimeSpan(TimeUnit.SECONDS)
            mapOf("deadlines" to epoch, "reminders" to epoch, "timeouts" to seconds, "pauses" to seconds)
                .forEach { (map, semantic) ->
                    schema.value("state.$map").semanticType.assert().isNull()
                    schema.value("state.$map.k1").semanticType.assert().isEqualTo(semantic)
                    val pattern = descriptor.dynamic.single { it.pattern == "state.$map.{key}" }
                    pattern.semantic.assert().isEqualTo(semantic)
                    // A Map<String, Long?> holds null values, and its pattern says so.
                    val nullable = map in setOf("reminders", "pauses")
                    schema.value("state.$map.k1").nullable.assert().isEqualTo(nullable)
                    pattern.nullable.assert().isEqualTo(nullable)
                    // Relative time takes a time, never a duration.
                    val relative = listOf(FilterOperator.PERIOD, FilterOperator.RECENT_DAYS)
                    if (semantic is Temporal) {
                        pattern.filter.operators.assert().containsAll(relative)
                        val field = QueryField("state.$map.k1")
                        listOf(PeriodFilter(field, PeriodUnit.DAY), RecentDaysFilter(field, 7)).forEach { filter ->
                            // Admitted, or admission throws.
                            QueryAdmission.Trusted.list(ListQuery(filter, limit = 1), schema)
                        }
                    } else {
                        pattern.filter.operators.assert().doesNotContainAnyElementsOf(relative)
                    }
                }
        }
    }

    @Test
    fun `x-wow-decimal, x-wow-money and x-wow-duration map to numeric formats and time spans`() {
        runTest {
            val schema = orderSchema()
            schema.value("state.rate").semanticType.assert().isEqualTo(NumericFormat.Decimal(4))
            schema.value("state.lines.quantity").semanticType.assert().isEqualTo(NumericFormat.Decimal(3))
            schema.value("state.paid").semanticType.assert()
                .isEqualTo(NumericFormat.Money(currencyField = "currency", scale = 2))
            schema.value("state.tip").semanticType.assert().isEqualTo(NumericFormat.Money(currency = "JPY", scale = 1))
            // A fixed currency without a scale takes its standard fraction digits.
            schema.value(
                "state.total"
            ).semanticType.assert().isEqualTo(NumericFormat.Money(currency = "CNY", scale = 2))
            schema.value("state.timeout").semanticType.assert().isEqualTo(TimeSpan(TimeUnit.SECONDS))
        }
    }

    @Test
    fun `x-wow-reference names the declaring context when it names none`() {
        runTest {
            val schema = orderSchema()
            schema.value("state.buyerId").semanticType.assert()
                .isEqualTo(Reference(contextName = "shop", aggregateName = "member"))
            // On an array, every item refers.
            schema.value("state.productIds").items?.semanticType.assert()
                .isEqualTo(Reference(contextName = "catalog", aggregateName = "product"))
        }
    }

    @Test
    fun `x-wow-alias names the canonical field`() {
        runTest {
            val definition = orderSchema().definition
            definition.canonical(QueryField("state.customer")).assert().isEqualTo(QueryField("state.buyer"))
            definition.canonical(QueryField("state.client")).assert().isEqualTo(QueryField("state.buyer"))
            definition.canonical(QueryField("state.remark")).assert().isEqualTo(QueryField("state.note"))
            definition.canonical(
                QueryField("state.deliverTo.city")
            ).assert().isEqualTo(QueryField("state.shipping.city"))
        }
    }

    @Test
    fun `x-wow-sensitive and x-wow-mask map to the mask rule of each level`() {
        runTest {
            val schema = orderSchema()
            schema.value("state.phone").maskRule.assert()
                .isEqualTo(MaskRule(SensitivityLevel.DISPLAY, QueryMask.Keep(3, 4)))
            schema.value("state.password").maskRule.assert().isEqualTo(MaskRule(SensitivityLevel.CONFIDENTIAL))
            schema.value("state.address.street").maskRule?.level.assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)
            val email = checkNotNull(schema.value("state.email").maskRule)
            email.mask.assert().isEqualTo(QueryMask.Strategy(REDACT))
            email.compiled.mask(SensitiveValue.of("a@b.c", SensitivityLevel.DISPLAY)).assert().isEqualTo("[redacted]")
            schema.maskedFields.assert().contains(
                "state.address.street",
                "state.backupPhone",
                "state.email",
                "state.password",
                "state.phone",
                "state.token",
            )
            schema.field(QueryField("state.phone"))?.protection.assert().isEqualTo(SensitivityLevel.DISPLAY)
            schema.field(QueryField("state.password"))?.protection.assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)
            schema.field(QueryField("state.password"))?.comparable.assert().isFalse()
            schema.field(QueryField("state.phone"))?.comparable.assert().isFalse()
            schema.hasIncomparableFields.assert().isTrue()
            // The shipping address is the same Address type, so its street is protected too.
            schema.field(
                QueryField("state.shipping.street")
            )?.protection.assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)
        }
    }

    @Test
    fun `an unregistered mask strategy fails the schema build`() {
        runTest {
            assertThrows<QuerySchemaConflictException> { schemaOf(ManifestQuerySchemaSource(manifest())) }
        }
    }

    @Test
    fun `the source is keyed by aggregate and serves only the snapshot model`() {
        runTest {
            val source = ManifestQuerySchemaSource(manifest(), STRATEGIES)
            source.priority.assert().isEqualTo(QuerySchemaSourcePriority.MANIFEST)
            source.load(QuerySchemaContext(QueryModelRef.Snapshot(ORDER))).single().fields.keys
                .assert().containsExactly(QueryField("state"))
            source.load(
                QuerySchemaContext(QueryModelRef.Dataset(DatasetName.of(ORDER.context, ORDER.name)))
            ).assert().isEmpty()
            source.load(QuerySchemaContext(QueryModelRef.Snapshot(AggregateType("shop", "cart")))).assert().isEmpty()
            source.load(QuerySchemaContext(QueryModelRef.Snapshot(AggregateType("other", "order")))).assert().isEmpty()
            // An aggregate whose snapshots are off is declared too: its state reads are masked and admitted by it (#7536).
            ManifestQuerySchemaSource(manifest(snapshots = false), STRATEGIES)
                .load(QuerySchemaContext(QueryModelRef.Snapshot(ORDER))).single().fields.keys
                .assert().containsExactly(QueryField("state"))
            // Loaded once per aggregate.
            source.load(QuerySchemaContext(QueryModelRef.Snapshot(ORDER))).assert()
                .isSameAs(source.load(QuerySchemaContext(QueryModelRef.Snapshot(ORDER))))
        }
    }

    @Test
    fun `x-wow-index on the state root is informational`() {
        runTest {
            val manifest = manifest(
                defs = mapOf(
                    "State" to mapOf(
                        "type" to "object",
                        "properties" to mapOf("status" to mapOf("type" to "string")),
                        ManifestQueryKeywords.INDEX to listOf(mapOf("name" to "ix", "keys" to listOf("state.status"))),
                    ),
                ),
                state = "State",
            )
            val schema = schemaOf(ManifestQuerySchemaSource(manifest))
            schema.value("state.status").valueTypes.assert().containsExactly(QueryValueType.STRING)
        }
    }

    private fun structureManifest() = stateManifest(
        mapOf(
            "status" to mapOf(
                "type" to "string",
                "enum" to listOf("NEW", "PAID"),
                "title" to "Status",
                "description" to "The order status",
            ),
            "legacy" to mapOf("type" to "string", "deprecated" to true),
            "secret" to mapOf("type" to "string", "writeOnly" to true),
            "odd name" to mapOf("type" to "string"),
            "amount" to mapOf("type" to listOf("integer", "number", "null")),
            "either" to mapOf("type" to listOf("string", "object")),
            "oneOf" to mapOf("oneOf" to listOf(mapOf("type" to "string"), mapOf("type" to "integer"))),
            "attributes" to mapOf("type" to "object", "additionalProperties" to mapOf("type" to "string")),
            "anything" to mapOf("type" to "object", "additionalProperties" to true),
            "untyped" to mapOf("properties" to mapOf("a" to mapOf("type" to "boolean"))),
            "list" to mapOf("items" to mapOf("type" to "string")),
            "opaque" to emptyMap<String, Any?>(),
            "merged" to mapOf(
                "allOf" to listOf(
                    mapOf("type" to "object", "properties" to mapOf("a" to mapOf("type" to "string"))),
                    mapOf("type" to "object", "properties" to mapOf("b" to mapOf("type" to "integer"))),
                ),
            ),
            "node" to mapOf("\$ref" to "#/\$defs/Node"),
            "nothing" to mapOf("type" to "null"),
        ),
        extra = mapOf(
            "Node" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "name" to mapOf("type" to "string"),
                    "next" to mapOf("\$ref" to "#/\$defs/Node"),
                ),
            ),
        ),
    )

    @Test
    fun `structure keywords read as their query values`() {
        runTest {
            val schema = schemaOf(ManifestQuerySchemaSource(structureManifest()))
            schema.value("state.status").run {
                enumValues?.map { it.stringValue() }.assert().containsExactly("NEW", "PAID")
                title.assert().isEqualTo("Status")
                description.assert().isEqualTo("The order status")
            }
            schema.value("state.legacy").deprecated.assert().isEqualTo(QueryDeprecation())
            schema.field(QueryField("state.secret")).assert().isNull()
        }
    }

    @Test
    fun `type lists, compositions, maps and references read as their query values`() {
        runTest {
            val schema = schemaOf(ManifestQuerySchemaSource(structureManifest()))
            schema.value("state.amount").run {
                valueTypes.assert().containsExactly(QueryValueType.INTEGER, QueryValueType.DECIMAL)
                nullable.assert().isTrue()
            }
            schema.value("state.either").kind.assert().isEqualTo(QueryValueKind.UNION)
            schema.value("state.oneOf").kind.assert().isEqualTo(QueryValueKind.UNION)
            schema.value("state.attributes").additionalProperties?.valueTypes.assert()
                .isEqualTo(setOf(QueryValueType.STRING))
            schema.value("state.anything").additionalProperties?.kind.assert().isEqualTo(QueryValueKind.UNKNOWN)
            schema.value("state.untyped.a").valueTypes.assert().containsExactly(QueryValueType.BOOLEAN)
            schema.value("state.list").items?.valueTypes.assert().isEqualTo(setOf(QueryValueType.STRING))
            schema.value("state.opaque").kind.assert().isEqualTo(QueryValueKind.UNKNOWN)
            schema.value("state.merged.a").valueTypes.assert().containsExactly(QueryValueType.STRING)
            schema.value("state.merged.b").valueTypes.assert().containsExactly(QueryValueType.INTEGER)
            schema.value("state.node.name").valueTypes.assert().containsExactly(QueryValueType.STRING)
            // A recursive reference is not expanded again.
            schema.value("state.node.next").kind.assert().isEqualTo(QueryValueKind.UNKNOWN)
            schema.value("state.nothing").kind.assert().isEqualTo(QueryValueKind.NULL)
        }
    }

    @Test
    fun `sensitivity reaches map values and union branches`() {
        runTest {
            val sensitive = mapOf("level" to "display")
            val manifest = stateManifest(
                mapOf(
                    "contacts" to mapOf(
                        "type" to "object",
                        "additionalProperties" to mapOf("type" to "string"),
                        ManifestQueryKeywords.SENSITIVE to sensitive,
                    ),
                    "phones" to mapOf(
                        "type" to "array",
                        "items" to mapOf("type" to "string"),
                        ManifestQueryKeywords.SENSITIVE to sensitive,
                    ),
                    "code" to mapOf(
                        "anyOf" to listOf(mapOf("type" to "string"), mapOf("type" to "array", "items" to mapOf("type" to "string"))),
                        ManifestQueryKeywords.SENSITIVE to sensitive,
                        ManifestQueryKeywords.MASK to mapOf("keepPrefix" to 1),
                    ),
                ),
            )
            val schema = schemaOf(ManifestQuerySchemaSource(manifest))
            schema.value(
                "state.contacts"
            ).additionalProperties?.maskRule?.level.assert().isEqualTo(SensitivityLevel.DISPLAY)
            schema.value("state.phones").maskRule?.level.assert().isEqualTo(SensitivityLevel.DISPLAY)
            schema.value("state.code").maskRule?.mask.assert().isEqualTo(QueryMask.Keep(1, 0))
            schema.maskedFields.assert().contains("state.contacts.{key}", "state.phones", "state.code")
        }
    }

    @Test
    fun `malformed or misplaced keywords fail the schema build`() {
        runTest {
            val invalid = listOf(
                mapOf("type" to "integer", ManifestQueryKeywords.SENSITIVE to mapOf("level" to "display")),
                mapOf("type" to "string", ManifestQueryKeywords.SENSITIVE to mapOf("level" to "SECRET")),
                mapOf("type" to "string", ManifestQueryKeywords.SENSITIVE to "display"),
                mapOf("type" to "string", ManifestQueryKeywords.MASK to mapOf("keepPrefix" to 1)),
                mapOf(
                    "type" to "string",
                    ManifestQueryKeywords.SENSITIVE to mapOf("level" to "display"),
                    ManifestQueryKeywords.MASK to mapOf("keepPrefix" to -1),
                ),
                mapOf(
                    "type" to "string",
                    ManifestQueryKeywords.SENSITIVE to mapOf("level" to "display"),
                    ManifestQueryKeywords.MASK to mapOf("strategy" to REDACT, "keepPrefix" to 1),
                ),
                mapOf("type" to "string", ManifestQueryKeywords.TEMPORAL to mapOf("unit" to "seconds")),
                mapOf("type" to "integer", ManifestQueryKeywords.TEMPORAL to mapOf("pattern" to "yyyy")),
                mapOf(
                    "type" to "integer",
                    ManifestQueryKeywords.TEMPORAL to mapOf("unit" to "seconds", "pattern" to "yyyy")
                ),
                mapOf("type" to "object", ManifestQueryKeywords.TEMPORAL to mapOf("unit" to "seconds")),
                mapOf("type" to "number", ManifestQueryKeywords.DECIMAL to mapOf("scale" to 99)),
                mapOf("type" to "number", ManifestQueryKeywords.DECIMAL to emptyMap<String, Any?>()),
                mapOf("type" to "number", ManifestQueryKeywords.MONEY to mapOf("currency" to "XYZ")),
                mapOf("type" to "number", ManifestQueryKeywords.MONEY to mapOf("currencyField" to "currency")),
                mapOf("type" to "integer", ManifestQueryKeywords.DURATION to mapOf("unit" to "AGES")),
                // A unit is its lower-case word; the JDK's name is not one.
                mapOf("type" to "integer", ManifestQueryKeywords.DURATION to mapOf("unit" to "SECONDS")),
                mapOf("type" to "integer", ManifestQueryKeywords.TEMPORAL to mapOf("unit" to "MILLISECONDS")),
                mapOf("type" to "object", ManifestQueryKeywords.REFERENCE to mapOf("aggregate" to "member")),
                mapOf("type" to "string", ManifestQueryKeywords.REFERENCE to emptyMap<String, Any?>()),
                // The member names of 10.0's release candidates are not read as the aggregate.
                mapOf("type" to "string", ManifestQueryKeywords.REFERENCE to mapOf("aggregateName" to "member")),
                mapOf("type" to "string", ManifestQueryKeywords.ALIAS to listOf("not a path")),
                mapOf(
                    "type" to "number",
                    ManifestQueryKeywords.DECIMAL to mapOf("scale" to 2),
                    ManifestQueryKeywords.DURATION to mapOf("unit" to "seconds"),
                ),
                mapOf("type" to "string", "x" to 1, "\$ref" to "https://example.com/schema"),
                mapOf("\$ref" to "#/\$defs/Missing"),
                mapOf("type" to 1),
                mapOf("type" to "date"),
            )
            invalid.forEach { property ->
                assertThrows<QuerySchemaConflictException>("$property") {
                    schemaOf(ManifestQuerySchemaSource(stateManifest(mapOf("value" to property))))
                }
            }
        }
    }

    @Test
    fun `a sensitive property that is not a query path fails instead of dropping its protection`() {
        runTest {
            val manifest = stateManifest(
                mapOf(
                    "bad name" to mapOf("\$ref" to "#/\$defs/Secret"),
                ),
                extra = mapOf(
                    "Secret" to mapOf(
                        "type" to "object",
                        "properties" to mapOf(
                            "value" to mapOf(
                                "type" to "string",
                                ManifestQueryKeywords.SENSITIVE to mapOf("level" to "confidential"),
                            ),
                        ),
                    ),
                ),
            )
            assertThrows<QuerySchemaConflictException> { schemaOf(ManifestQuerySchemaSource(manifest)) }
        }
    }

    @Test
    fun `alternatives may not mask one path differently`() {
        runTest {
            fun masked(level: String) = mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "value" to mapOf("type" to "string", ManifestQueryKeywords.SENSITIVE to mapOf("level" to level)),
                ),
            )
            val manifest = stateManifest(
                mapOf(
                    "value" to mapOf("anyOf" to listOf(masked("display"), masked("confidential"), mapOf("type" to "string")))
                ),
            )
            assertThrows<QuerySchemaConflictException> { schemaOf(ManifestQuerySchemaSource(manifest)) }
        }
    }

    @Test
    fun `enclosing property sensitivity overrides referenced sensitive value type in arrays and maps`() {
        runTest {
            val display = mapOf("level" to "display")
            val confidential = mapOf("level" to "confidential")
            val manifest = stateManifest(
                mapOf(
                    "items" to mapOf(
                        "type" to "array",
                        "items" to mapOf("\$ref" to "#/\$defs/MaskedText"),
                        ManifestQueryKeywords.SENSITIVE to confidential,
                    ),
                    "params" to mapOf(
                        "type" to "object",
                        "additionalProperties" to mapOf("\$ref" to "#/\$defs/MaskedText"),
                        ManifestQueryKeywords.SENSITIVE to confidential,
                    ),
                ),
                extra = mapOf(
                    "MaskedText" to mapOf(
                        "type" to "string",
                        ManifestQueryKeywords.SENSITIVE to display,
                        ManifestQueryKeywords.MASK to mapOf("keepPrefix" to 2, "keepSuffix" to 2),
                    ),
                ),
            )
            val schema = schemaOf(ManifestQuerySchemaSource(manifest))
            schema.value("state.items").maskRule?.level.assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)
            schema.value("state.items").items?.maskRule.assert().isNull()
            schema.value("state.params").additionalProperties?.maskRule?.level.assert()
                .isEqualTo(SensitivityLevel.CONFIDENTIAL)
            val payload = me.ahoo.wow.spi.json.WowJson.mapper.readTree(
                """{"state":{"items":["secret1"],"params":{"a":"secret2"}}}"""
            ) as tools.jackson.databind.node.ObjectNode
            val masked = me.ahoo.wow.query.mask.SchemaMasker.create(schema)!!.mask(payload).path("state")
            masked.path("items").isEmpty.assert().isTrue()
            masked.path("params").isEmpty.assert().isTrue()
        }
    }

    @Test
    fun `enclosing property sensitivity clears descendant mask rules across nested arrays and string-domain unions`() {
        runTest {
            val display = mapOf("level" to "display")
            val confidential = mapOf("level" to "confidential")
            val manifest = stateManifest(
                mapOf(
                    "matrix" to mapOf(
                        "type" to "array",
                        "items" to mapOf(
                            "type" to "array",
                            "items" to mapOf("\$ref" to "#/\$defs/MaskedText"),
                        ),
                        ManifestQueryKeywords.SENSITIVE to confidential,
                    ),
                    "contact" to mapOf(
                        "anyOf" to listOf(
                            mapOf("\$ref" to "#/\$defs/MaskedText"),
                            mapOf(
                                "type" to "array",
                                "items" to mapOf("\$ref" to "#/\$defs/MaskedText"),
                            ),
                            mapOf("type" to "null"),
                        ),
                        ManifestQueryKeywords.SENSITIVE to confidential,
                    ),
                ),
                extra = mapOf(
                    "MaskedText" to mapOf(
                        "type" to "string",
                        ManifestQueryKeywords.SENSITIVE to display,
                        ManifestQueryKeywords.MASK to mapOf("keepPrefix" to 2, "keepSuffix" to 2),
                    ),
                ),
            )
            val schema = schemaOf(ManifestQuerySchemaSource(manifest))
            val matrix = schema.value("state.matrix")
            matrix.maskRule?.level.assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)
            matrix.items?.maskRule.assert().isNull()
            matrix.items?.items?.maskRule.assert().isNull()

            val contact = schema.value("state.contact")
            contact.maskRule?.level.assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)
            contact.alternatives.forEach { branch ->
                branch.maskRule.assert().isNull()
                branch.items?.maskRule.assert().isNull()
            }

            val masker = me.ahoo.wow.query.mask.SchemaMasker.create(schema)!!
            val scalarPayload = me.ahoo.wow.spi.json.WowJson.mapper.readTree(
                """{"state":{"matrix":[["secret1"]],"contact":"secret2"}}"""
            ) as tools.jackson.databind.node.ObjectNode
            val maskedScalar = masker.mask(scalarPayload).path("state")
            maskedScalar.path("matrix").isEmpty.assert().isTrue()
            maskedScalar.path("contact").stringValue().assert().isEqualTo("*******")

            val arrayPayload = me.ahoo.wow.spi.json.WowJson.mapper.readTree(
                """{"state":{"contact":["secret3"]}}"""
            ) as tools.jackson.databind.node.ObjectNode
            val maskedArray = masker.mask(arrayPayload).path("state")
            maskedArray.path("contact").isEmpty.assert().isTrue()
        }
    }
}
