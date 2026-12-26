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

package me.ahoo.wow.query.mask

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.memory.InMemoryQueryStorageAdapter
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.ManifestFixtures
import me.ahoo.wow.query.schema.ManifestQuerySchemaSource
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaConflictException
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaDeclarationBuilder
import me.ahoo.wow.query.schema.QuerySchemaSource
import me.ahoo.wow.query.schema.QuerySchemaSourcePriority
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.querySchemaRegistration
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/**
 * A property a schema marks `writeOnly` is never answered and never published, sensitive or not (#7711): nothing
 * reads it back. A stored payload holds one in two ways, and each was answered and published as stored:
 * - a schema the module declares marks `writeOnly` a property its class writes, so every state the node writes, and
 *   the one it publishes, holds it;
 * - a class made a written property `WRITE_ONLY` (`@JsonProperty(access = WRITE_ONLY)`, which the generator writes as
 *   `writeOnly`) after states and events that hold it were stored: a read of them, and a stream that publishes an
 *   event's body as stored (one an older node committed during the rolling upgrade, or a sink catching up), hold it.
 *
 * So a read leaves it out of a state, a snapshot's record, an event's body and a scheduled command, at any depth, the
 * reader keeping its name out of the closed object's names; a writer's mask, which removes nothing else, leaves it
 * out of a state and an event's body. A shape where its removal would not be decided, which the build refuses, a node
 * refuses too: alternatives or parts of one value that disagree on the name, an object that stays open beside it, and
 * a recursive type that holds one.
 */
class WriteOnlyMasksTest {
    private val type = ManifestFixtures.ORDER
    private val pan = mapOf(
        "type" to "string",
        "writeOnly" to true,
        "x-wow-sensitive" to mapOf("level" to "confidential"),
    )
    private val pin = mapOf("type" to "string", "writeOnly" to true)
    private val string = mapOf("type" to "string")

    private fun classOf(name: String, vararg properties: Pair<String, Any?>): Map<String, Any?> =
        mapOf("type" to "object", "x-wow-class" to "shop.$name", "properties" to mapOf(*properties))

    private fun ref(name: String) = mapOf("\$ref" to Manifest.schemaRef(name))

    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                type.context,
                aggregates = listOf(
                    AggregateManifest(
                        type.name,
                        state = StateManifest(Manifest.schemaRef("Wallet")),
                        commands = listOf(CommandManifest("Pay", schema = Manifest.schemaRef("Pay"))),
                        events = listOf(EventManifest("Paid", schema = Manifest.schemaRef("Paid"))),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "Wallet" to classOf(
                "Wallet",
                "pan" to pan,
                "pin" to pin,
                "note" to string,
                "card" to ref("Card"),
                "cards" to mapOf("type" to "array", "items" to ref("Card")),
                "byKey" to mapOf("type" to "object", "additionalProperties" to ref("Card")),
            ),
            "Card" to classOf("Card", "cvv" to pan, "last4" to string),
            "Paid" to mapOf("type" to "object", "properties" to mapOf("pan" to pan, "sku" to string)),
            "Pay" to mapOf("type" to "object", "properties" to mapOf("pan" to pan, "note" to string)),
        ),
    )

    private val masks = PayloadMasks(manifest)

    private fun json(text: String): JsonNode = WowJson.mapper.readTree(text)

    private val stored = """{"pan":"4111111111111111","pin":"1234","note":"n",""" +
        """"card":{"cvv":"123","last4":"1111"},"cards":[{"cvv":"456","last4":"2222"}],""" +
        """"byKey":{"k":{"cvv":"789","last4":"3333"}}}"""
    private val answered = """{"note":"n","card":{"last4":"1111"},"cards":[{"last4":"2222"}],""" +
        """"byKey":{"k":{"last4":"3333"}}}"""

    @Test
    fun `a state read and a snapshot's record leave it out, sensitive or not, at any depth`() {
        masks.state(type, json(stored)).toString().assert().isEqualTo(answered)
        val schema = runBlocking { ManifestFixtures.schemaOf(ManifestQuerySchemaSource(manifest)) }
        val record = json("""{"state":$stored}""") as ObjectNode
        checkNotNull(SchemaMasker.create(schema)).mask(record)["state"].toString().assert().isEqualTo(answered)
        // Nor is it a query path, as before: a declared name, removed by it.
        val state = checkNotNull(schema.root.properties["state"])
        state.properties.keys.assert().containsExactlyInAnyOrder("note", "card", "cards", "byKey")
        state.removedNames.assert().containsExactlyInAnyOrder("pan", "pin")
    }

    @Test
    fun `an event's body and a scheduled command leave it out`() {
        masks.event(type, "Paid", 1, json("""{"pan":"4111111111111111","sku":"s"}""")).toString()
            .assert().isEqualTo("""{"sku":"s"}""")
        val schedule = json(
            """{"commandType":"${type.context}.${type.name}.Pay","command":{"pan":"4111111111111111","note":"n"}}""",
        )
        masks.event(type, Schedules.SCHEDULE_SET, 1, schedule)["command"].toString()
            .assert().isEqualTo("""{"note":"n"}""")
    }

    @Test
    fun `a writer's mask of a state and of an event's body leaves it out, as a read does`() {
        // A writer's mask is a read's (#7827): an undeclared name is left out too, where it once was kept.
        val state = checkNotNull(masks.stateMaskOf(type, revealsDisplay = false))
        state.written(json(stored.replace("\"note\":\"n\"", "\"note\":\"n\",\"added\":1"))).toString().assert()
            .isEqualTo(answered)
        val event = checkNotNull(masks.eventMaskOf(type, "Paid", revealsDisplay = false))
        event.written(json("""{"pan":"4111111111111111","sku":"s","added":1}""")).toString()
            .assert().isEqualTo("""{"sku":"s"}""")
    }

    @Test
    fun `a nullable reference is no union, its write-only name removed`() {
        val card = classOf("Card", "number" to pin, "last4" to string)
        val shapes = ManifestFixtures.stateManifest(
            mapOf("maybe" to mapOf("anyOf" to listOf(mapOf("type" to "null"), ref("Card")))),
            extra = mapOf("Card" to card),
        )
        val masks = PayloadMasks(shapes)
        val stored = """{"maybe":{"number":"1","last4":"x"}}"""
        masks.state(type, json(stored)).toString().assert().isEqualTo("""{"maybe":{"last4":"x"}}""")
        checkNotNull(masks.stateMaskOf(type, revealsDisplay = false)).written(json(stored)).toString().assert()
            .isEqualTo("""{"maybe":{"last4":"x"}}""")
    }

    @Test
    fun `a scheduled command whose schema has a removal below a union is answered null, read and published`() {
        val charge = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "payment" to mapOf("oneOf" to listOf(classOf("Card", "pin" to pin), classOf("Voucher", "code" to string))),
            ),
        )
        val scheduling = Manifest(
            contexts = listOf(
                ContextManifest(
                    type.context,
                    aggregates = listOf(
                        AggregateManifest(
                            type.name,
                            state = StateManifest(Manifest.schemaRef("Wallet")),
                            commands = listOf(CommandManifest("Charge", schema = Manifest.schemaRef("Charge"))),
                        ),
                    ),
                ),
            ),
            defs = manifest.defs + ("Charge" to charge),
        )
        val masks = PayloadMasks(scheduling)
        val schedule = json(
            """{"commandType":"${type.context}.${type.name}.Charge","command":{"payment":{"pin":"1234"}}}""",
        )
        masks.event(type, Schedules.SCHEDULE_SET, 1, schedule)["command"].isNull.assert().isTrue()
        checkNotNull(
            masks.eventMaskOf(type, Schedules.SCHEDULE_SET, revealsDisplay = false)
        ).written(schedule)["command"]
            .isNull.assert().isTrue()
    }

    /** The shapes whose removal by name no node could decide, each with the name its refusal names. */
    private fun undecided(): Map<String, Pair<Map<String, Any?>, String>> =
        disagreeingUnions() + belowUnions() + unremovable()

    /**
     * The shapes with a removal below a union whose alternatives disagree on the name or hold an open value, each with
     * the name its refusal names.
     */
    private fun disagreeingUnions(): Map<String, Pair<Map<String, Any?>, String>> {
        val written = classOf("A", "code" to pin, "a" to string)
        val readable = classOf("B", "code" to string)
        return mapOf(
            "alternatives" to (mapOf("oneOf" to listOf(written, readable)) to "code"),
            "an open alternative" to
                (mapOf("oneOf" to listOf(written, mapOf("type" to "object", "additionalProperties" to string))) to "code"),
            "a disagreement one level down" to (
                mapOf(
                    "oneOf" to listOf(
                        classOf("ByCard", "card" to classOf("CardSecret", "number" to pin)),
                        classOf("ByVoucher", "card" to classOf("Voucher", "number" to string)),
                    ),
                ) to "card.number"
                ),
            "an open map one level down" to (
                mapOf(
                    "oneOf" to listOf(
                        classOf("ByCard", "card" to classOf("Card", "number" to pin)),
                        classOf("ByMap", "card" to mapOf("type" to "object", "additionalProperties" to string)),
                    ),
                ) to "number"
                ),
            "a map beside a removal below a union" to (
                mapOf(
                    "oneOf" to listOf(
                        classOf("A", "card" to mapOf("type" to "object", "additionalProperties" to string)),
                        mapOf("type" to "object", "additionalProperties" to classOf("Wallet", "secret" to pin)),
                    ),
                ) to "secret"
                ),
            "the reverse" to (
                mapOf(
                    "oneOf" to listOf(
                        classOf("A", "card" to classOf("Wallet", "secret" to pin)),
                        mapOf(
                            "type" to "object",
                            "additionalProperties" to mapOf("type" to "object", "additionalProperties" to string),
                        ),
                    ),
                ) to "secret"
                ),
            "a class of no type beside a removal" to
                (mapOf("oneOf" to listOf(written, mapOf("x-wow-class" to "shop.X"))) to "code"),
        )
    }

    /** The other shapes with a removal below a union, each with the name its refusal names. */
    private fun belowUnions(): Map<String, Pair<Map<String, Any?>, String>> {
        val written = classOf("A", "code" to pin, "a" to string)
        val readable = classOf("B", "code" to string)
        fun tuple(id: String, value: Map<String, Any?>) =
            mapOf("type" to "array", "prefixItems" to listOf(mapOf("const" to id), value))
        return mapOf(
            "alternatives that agree" to
                (mapOf("oneOf" to listOf(written, classOf("C", "code" to pin, "c" to string))) to "code"),
            "one alternative removing" to (mapOf("oneOf" to listOf(written, classOf("D", "d" to string))) to "code"),
            "a sealed type's data object beside one removing" to (
                mapOf(
                    "oneOf" to listOf(
                        classOf("Keyed", "key" to pin),
                        mapOf("type" to "object", "x-wow-class" to "shop.Open"),
                    ),
                ) to "key"
                ),
            "a sibling held" to (
                mapOf(
                    "oneOf" to listOf(
                        classOf("Password", "secret" to pin),
                        classOf("Mfa", "primary" to classOf("Primary", "secret" to pin)),
                    ),
                ) to "secret"
                ),
            "a removing object beside a list" to (
                mapOf("oneOf" to listOf(classOf("Card", "number" to pin), mapOf("type" to "array", "items" to string))) to
                    "number"
                ),
            "a tuple's two positions" to (
                mapOf("type" to "array", "prefixItems" to listOf(classOf("P", "code" to pin), classOf("Q", "q" to string))) to
                    "code"
                ),
            "a type id's tuple" to (mapOf("oneOf" to listOf(tuple("a", written), tuple("b", readable))) to "code"),
        )
    }

    /** The shapes a removal by name misses with no union above it, each with the name its refusal names. */
    private fun unremovable(): Map<String, Pair<Map<String, Any?>, String>> {
        val written = classOf("A", "code" to pin, "a" to string)
        return mapOf(
            "a recursion" to (ref("Node") to "secret"),
            "an array's items" to (mapOf("type" to "array", "items" to pin) to "value"),
            "a map's values" to (mapOf("type" to "object", "additionalProperties" to pin) to "value"),
            "a tuple's position" to (mapOf("type" to "array", "prefixItems" to listOf(string, pin)) to "value"),
            "an alternative" to (mapOf("oneOf" to listOf(pin, mapOf("type" to "integer"))) to "value"),
            "below a name no query path takes" to (classOf("Odd", "a b" to classOf("P", "p" to pin)) to "a b"),
            "below a key no walk reads" to
                ((written + ("patternProperties" to mapOf("^x" to classOf("X", "p" to pin)))) to "patternProperties"),
        )
    }

    @Test
    fun `a shape where the name's removal would not be decided is refused by the node, as the build refuses it`() {
        undecided().forEach { (shape, case) ->
            val (value, name) = case
            val extra = mapOf(
                "B" to classOf("B", "code" to string),
                "Node" to classOf("Node", "next" to ref("Node"), "secret" to pin),
            )
            val shapes = ManifestFixtures.stateManifest(mapOf("value" to value), extra = extra)
            assertThrows<QuerySchemaConflictException> { PayloadMasks(shapes).state(type, json("{}")) }.message
                .assert().describedAs(shape).contains("write-only", name)
        }
        val root = ManifestFixtures.manifest(
            defs = mapOf(
                "State" to mapOf("type" to "object", "writeOnly" to true, "properties" to mapOf("a" to string)),
            ),
            state = "State",
        )
        assertThrows<QuerySchemaConflictException> { PayloadMasks(root).state(type, json("{}")) }.message
            .assert().contains("write-only")
    }

    @Test
    fun `a declared write-only property is removed by its path, beside other names, typed or free, read and written`() {
        val shapes = ManifestFixtures.stateManifest(
            mapOf(
                // A free object: its declared name removed, its other names kept.
                "open" to (classOf("A", "code" to pin, "a" to string) + ("additionalProperties" to true)),
                // A typed map beside a declared property with nothing to remove below it.
                "box" to (
                    classOf("Box", "note" to classOf("Note", "cvv" to string)) +
                        ("additionalProperties" to classOf("Card", "cvv" to pin))
                    ),
            ),
        )
        val stored = """{"open":{"code":"k","a":"x","extra":"e"},"box":{"note":{"cvv":"1"},"k":{"cvv":"2"}}}"""
        val answered = """{"open":{"a":"x","extra":"e"},"box":{"note":{"cvv":"1"},"k":{}}}"""
        val masks = PayloadMasks(shapes)
        masks.state(type, json(stored)).toString().assert().isEqualTo(answered)
        checkNotNull(masks.stateMaskOf(type, revealsDisplay = false)).written(json(stored)).toString().assert()
            .isEqualTo(answered)
    }

    @Test
    fun `a mark resolved through a reference or a part removes the property`() {
        val shapes = ManifestFixtures.stateManifest(
            mapOf(
                "byRef" to ref("Secret"),
                "byPart" to mapOf("allOf" to listOf(string, mapOf("writeOnly" to true))),
                "note" to string,
            ),
            extra = mapOf("Secret" to pin),
        )
        val stored = """{"byRef":"r","byPart":"p","note":"n"}"""
        val answered = """{"note":"n"}"""
        val masks = PayloadMasks(shapes)
        masks.state(type, json(stored)).toString().assert().isEqualTo(answered)
        checkNotNull(masks.stateMaskOf(type, revealsDisplay = false)).written(json(stored)).toString().assert()
            .isEqualTo(answered)
    }

    @Test
    fun `a query path reaches no declared write-only name through its object's map`() {
        // An object with a declared write-only name beside typed other names, as an any-getter's class is written.
        val tags = classOf("Tags", "secret" to pin, "label" to string) + ("additionalProperties" to string)
        val schema = runBlocking {
            ManifestFixtures.schemaOf(ManifestQuerySchemaSource(ManifestFixtures.stateManifest(mapOf("tags" to tags))))
        }
        val secret = QueryField("state.tags.secret")
        val sorted = listOf(Sort(secret, Sort.Direction.ASC))
        mapOf<String, () -> Unit>(
            "a filter" to { QueryAdmission.Trusted.count(CountQuery(EqualFilter(secret, "1234")), schema) },
            "a sort" to { QueryAdmission.Trusted.list(ListQuery(MatchAllFilter, sort = sorted), schema) },
            "a terms aggregation" to {
                val terms = AggregationGroup.Terms(secret, "secret")
                QueryAdmission.Trusted.aggregate(
                    AggregationQuery(groupBy = listOf(terms), metrics = listOf(AggregationMetric.Count("count"))),
                    schema,
                )
            },
            "a keyset cursor" to { QueryAdmission.Trusted.cursor(CursorQuery(sort = sorted), schema) },
        ).forEach { (query, admit) ->
            assertThrows<QuerySchemaValidationException>(query) { admit() }
        }
        // Another name is the map's key, as before.
        QueryAdmission.Trusted.count(CountQuery(EqualFilter(QueryField("state.tags.other"), "x")), schema)
    }

    @Test
    fun `a code declaration that replaces a container keeps the names its Manifest removes`() {
        val manifest = ManifestFixtures.stateManifest(
            mapOf("lines" to mapOf("type" to "array", "items" to classOf("Line", "pin" to pin, "sku" to string))),
        )
        // A bean's declaration of the list, of higher priority, which says nothing of the write-only name.
        val bean = object : QuerySchemaSource {
            override val priority: Int = QuerySchemaSourcePriority.BEAN
            override suspend fun load(context: QuerySchemaContext) = BeanQuerySchemaSource(
                listOf(
                    querySchemaRegistration(QueryModelRef.Snapshot(type)) {
                        field("state.lines") { items { property("sku") { types(QueryValueType.STRING) } } }
                    },
                ),
            ).load(context)
        }
        val schema = runBlocking {
            DefaultQueryModelSchemaProvider(
                QuerySchemaContext(QueryModelRef.Snapshot(type)),
                listOf(ManifestQuerySchemaSource(manifest), bean),
                InMemoryQueryStorageAdapter,
            ).schema()
        }
        val record = json("""{"state":{"lines":[{"pin":"1234","sku":"s"}]}}""") as ObjectNode
        checkNotNull(SchemaMasker.create(schema)).mask(record)["state"].toString().assert()
            .isEqualTo("""{"lines":[{"sku":"s"}]}""")
    }

    @Test
    fun `parts or siblings that add the mark are read as one object, its name removed`() {
        val readable = classOf("B", "code" to string, "a" to string)
        val shapes = ManifestFixtures.stateManifest(
            mapOf(
                "parts" to mapOf("allOf" to listOf(readable, mapOf("properties" to mapOf("code" to pin)))),
                "siblings" to (ref("B") + ("properties" to mapOf("code" to pin))),
            ),
            extra = mapOf("B" to readable),
        )
        val stored = """{"parts":{"code":"k","a":"x"},"siblings":{"code":"k","a":"x"}}"""
        val answered = """{"parts":{"a":"x"},"siblings":{"a":"x"}}"""
        val masks = PayloadMasks(shapes)
        masks.state(type, json(stored)).toString().assert().isEqualTo(answered)
        checkNotNull(masks.stateMaskOf(type, revealsDisplay = false)).written(json(stored)).toString().assert()
            .isEqualTo(answered)
    }

    @Test
    fun `a stored node of another kind than its schema's fails the read where a removal is at or below it`() {
        val card = classOf("Card", "number" to pin)
        val shapes = ManifestFixtures.stateManifest(
            mapOf(
                "card" to card,
                "cards" to mapOf("type" to "array", "items" to card),
                "note" to classOf("Note", "a" to string),
            ),
        )
        val masks = PayloadMasks(shapes)
        // A list where the schema says an object holding a write-only name, and the reverse: the masker's answer.
        listOf("""{"card":[{"number":"1"}]}""", """{"cards":{"number":"1"}}""").forEach { stored ->
            assertThrows<QueryExecutionException>(stored) { masks.state(type, json(stored)) }
            assertThrows<QueryExecutionException>(stored) {
                checkNotNull(masks.stateMaskOf(type, revealsDisplay = false)).written(json(stored))
            }
        }
        // Of another kind with no removal below it: left out, read and written (#7827), where it was answered as stored.
        masks.state(type, json("""{"note":[1]}""")).toString().assert().isEqualTo("{}")
        checkNotNull(masks.stateMaskOf(type, revealsDisplay = false)).written(json("""{"note":[1]}""")).toString()
            .assert().isEqualTo("{}")
    }

    @Test
    fun `an empty container of another kind than a removing object's is left out, read and written`() {
        // It holds no write-only value, so it never failed; it is of a kind its schema does not admit, so it is left
        // out (#7827), where it was answered as stored.
        val shapes = ManifestFixtures.stateManifest(mapOf("card" to classOf("Card", "number" to pin)))
        val masks = PayloadMasks(shapes)
        val stored = """{"card":[]}"""
        val answered = "{}"
        masks.state(type, json(stored)).toString().assert().isEqualTo(answered)
        checkNotNull(masks.stateMaskOf(type, revealsDisplay = false)).written(json(stored)).toString().assert()
            .isEqualTo(answered)
    }

    /** The snapshot schema of [manifest] under a bean's declaration [declare], of higher priority. */
    private fun withBean(manifest: Manifest, declare: QuerySchemaDeclarationBuilder.() -> Unit) = runBlocking {
        val bean = object : QuerySchemaSource {
            override val priority: Int = QuerySchemaSourcePriority.BEAN
            override suspend fun load(context: QuerySchemaContext) =
                BeanQuerySchemaSource(
                    listOf(querySchemaRegistration(QueryModelRef.Snapshot(type), declare))
                ).load(context)
        }
        DefaultQueryModelSchemaProvider(
            QuerySchemaContext(QueryModelRef.Snapshot(type)),
            listOf(ManifestQuerySchemaSource(manifest), bean),
            InMemoryQueryStorageAdapter,
        ).schema()
    }

    @Test
    fun `a code declaration that makes a removing object a scalar, or names a removed name, is refused`() {
        val scalar = ManifestFixtures.stateManifest(mapOf("card" to classOf("Credentials", "password" to pin)))
        assertThrows<QuerySchemaConflictException> {
            withBean(scalar) {
                field("state.card") {
                    kind(QueryValueKind.SCALAR)
                    types(QueryValueType.STRING)
                }
            }
        }.message.assert().isEqualTo("Query schema field that removes write-only names must be an object.")
        assertThrows<QuerySchemaConflictException> {
            withBean(scalar) { field("state.card.password") { types(QueryValueType.STRING) } }
        }.message.assert().contains("write-only", "state.card.password")
    }
}
