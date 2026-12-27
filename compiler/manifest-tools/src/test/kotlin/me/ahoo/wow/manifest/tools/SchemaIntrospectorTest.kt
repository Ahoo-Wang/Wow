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

package me.ahoo.wow.manifest.tools

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonValue
import jakarta.validation.constraints.Email
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Positive
import jakarta.validation.constraints.Size
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.Description
import me.ahoo.wow.api.annotation.Summary
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.moneySchema
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.schema.SchemaOverrideResources
import me.ahoo.wow.spi.SystemCommandGroups
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.snapshot.SnapshotRebuilds
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.JsonNode
import java.io.File
import java.math.BigDecimal
import java.math.BigInteger
import java.net.URLClassLoader
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SchemaIntrospectorTest {
    data class Money(val cents: Long) {
        @JsonValue
        fun text(): String = "$cents"

        companion object {
            @JvmStatic
            @com.fasterxml.jackson.annotation.JsonCreator
            fun of(text: String): Money = Money(text.toLong())
        }
    }

    @tools.jackson.databind.annotation.JsonSerialize(using = tools.jackson.databind.ser.std.ToStringSerializer::class)
    data class CustomCode(val raw: String)

    data class CustomCodeState(val id: String, val code: CustomCode)

    enum class Color { RED, GREEN }

    data class AddItem(
        @JsonProperty("sku") val productId: String,
        val quantity: Int = 1,
        val note: String?,
        val color: Color,
        val price: Money,
        val tags: List<Tag> = emptyList(),
        val mainTag: Tag? = null,
    )

    data class Tag(val name: String)

    class CartState(val id: String) {
        var owner: String? = null
        val items = mutableMapOf<String, Int>()
    }

    private fun fragment(): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = "shop",
                aggregates = listOf(
                    AggregateManifest(
                        name = "cart",
                        state = StateManifest(schemaRef(CartState::class.java.name)),
                        commands = listOf(CommandManifest("AddItem", schema = schemaRef(AddItem::class.java.name))),
                    ),
                ),
            ),
        ),
    )

    private val introspector = SchemaIntrospector(javaClass.classLoader, mapOf(Money::class.java.name to moneySchema))

    @Test
    fun `schemas should follow what Jackson writes`() {
        val completed = introspector.complete(fragment())
        completed.unresolvedSchemaRefs.assert().isEmpty()
        val addItem = defOf(completed, AddItem::class.java)
        addItem["type"].assert().isEqualTo("object")
        val properties = addItem["properties"] as Map<*, *>
        properties.keys.assert()
            .containsExactlyInAnyOrder("sku", "quantity", "note", "color", "price", "tags", "mainTag")
        // Required: non-null constructor parameters without a default.
        (addItem["required"] as List<*>).assert().containsExactlyInAnyOrder("sku", "color", "price")
        properties["note"].assert().isEqualTo(mapOf("type" to listOf("string", "null")))
        properties["color"].assert().isEqualTo(mapOf("\$ref" to schemaRef("shop.SchemaIntrospectorTest.Color")))
        defOf(completed, Color::class.java).assert().isEqualTo(
            mapOf("type" to "string", "enum" to listOf("RED", "GREEN"), "x-wow-class" to Color::class.java.name),
        )
        properties["price"].assert().isEqualTo(mapOf("\$ref" to schemaRef("shop.SchemaIntrospectorTest.Money")))
        // Every non-scalar type is a definition in $defs.
        properties["tags"].assert().isEqualTo(
            mapOf("type" to "array", "items" to mapOf("\$ref" to schemaRef("shop.SchemaIntrospectorTest.Tag"))),
        )
        defOf(completed, Tag::class.java).assert().isEqualTo(
            mapOf(
                "type" to "object",
                "properties" to mapOf("name" to mapOf("type" to "string")),
                "required" to listOf("name"),
                "x-wow-class" to Tag::class.java.name,
            ),
        )
        val items = (defOf(completed, CartState::class.java)["properties"] as Map<*, *>)["items"]
        items.assert().isEqualTo(
            mapOf(
                "type" to "object",
                "additionalProperties" to mapOf("type" to "integer", "format" to "int32"),
                "propertyNames" to mapOf("type" to "string"),
            ),
        )
        completed.defs.keys.assert().containsExactly(
            "shop.SchemaIntrospectorTest.Color",
            "shop.SchemaIntrospectorTest.Money",
            "shop.SchemaIntrospectorTest.Tag",
            "shop.cart",
            "shop.cart.AddItem",
        )
    }

    /** A command of another context a saga derives, which only its schema reference names in this Manifest. */
    data class ReserveStock(val quantity: Int)

    @Test
    fun `a command a subscription refers to by its schema should get its schema too`() {
        val saga = SubscriptionManifest(
            name = "OrderSaga.onPlaced",
            kind = SubscriptionKind.SAGA,
            source = SubscriptionSource(),
            function = FunctionManifest(FunctionKind.SAGA, "shop", "OrderSaga", "onPlaced"),
            derives = listOf("shop.cart.AddItem", schemaRef(ReserveStock::class.java.name)),
        )
        val fragment = fragment()
        val withSaga = fragment.copyWith(contexts = fragment.contexts.map { it.copyWith(subscriptions = listOf(saga)) })
        val completed = introspector.complete(withSaga)
        completed.unresolvedSchemaRefs.assert().isEmpty()
        defOf(completed, ReserveStock::class.java)["required"].assert().isEqualTo(listOf("quantity"))
    }

    @Test
    fun `the state fingerprint should be the kernel's`() {
        val completed = introspector.complete(fragment())
        val model = AggregateModel(
            AggregateType("shop", "cart"),
            CartState::class.java,
            { CartState(it.id) },
            emptyMap(),
            emptyMap(),
            emptyList(),
            emptyList(),
        )
        completed.contexts.single().aggregates.single().state.fingerprint.assert()
            .isEqualTo(EventCodec().stateSchemaFingerprint(model))
    }

    @Test
    fun `the fingerprint of a state that holds polymorphic values should be the kernel's, their subtypes included`() {
        val type = SealedTypeSchemasTest.Garage::class.java
        val model = AggregateModel<SealedTypeSchemasTest.Garage>(
            AggregateType("shop", "plan"),
            type,
            { error("No garage is created.") },
            emptyMap(),
            emptyMap(),
            emptyList(),
            emptyList(),
        )
        StateJson.shape(type).assert().contains("vehicle:oneOf(PROPERTY @class;")
        introspector.complete(stateFragment(type)).contexts.single().aggregates.single().state.fingerprint.assert()
            .isEqualTo(StateJson.fingerprint(type))
            .isEqualTo(EventCodec().stateSchemaFingerprint(model))
    }

    @Test
    fun `an override should replace the schema of a type Jackson writes with a custom serializer`() {
        val completed = introspector.complete(fragment())
        val properties = defOf(completed, AddItem::class.java)["properties"] as Map<*, *>
        properties["price"].assert().isEqualTo(mapOf("\$ref" to schemaRef("shop.SchemaIntrospectorTest.Money")))
        defOf(completed, Money::class.java).assert().isEqualTo(
            mapOf("type" to "string", "pattern" to "^[0-9]+$", "x-wow-class" to Money::class.java.name),
        )
    }

    @Test
    fun `a type Jackson does not write as an object should need an override`() {
        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader).complete(stateFragment(CustomCodeState::class.java))
        }.message.assert().contains("Jackson does not write ${CustomCode::class.java.name} as an object")
            .contains("schemaOverrides")
    }

    @Test
    fun `an override that is not a JSON object should be refused`() {
        assertThrows<IllegalArgumentException> {
            SchemaIntrospector(javaClass.classLoader, mapOf(Money::class.java.name to "[]")).complete(fragment())
        }
    }

    @Test
    fun `an override that holds another value where the reader takes a schema object should be refused, naming it`() {
        // Wow's reader takes a schema object for a property, a member of allOf, an alternative and a tuple's position,
        // and refuses a boolean schema there; a module that declares one would build and fail at its start.
        val declared = mapOf(
            """{"type":"object","properties":{"note":true}}""" to
                "properties.note is true, where a schema object belongs: write {}.",
            """{"type":"object","properties":{"note":false}}""" to
                "properties.note is false, where a schema object belongs: leave the property out.",
            """{"type":"object","properties":{"note":{"not":{}}}}""" to
                "properties.note uses {\"not\": {}}, which is outside the Manifest's schema dialect: leave the property out.",
            """{"allOf":[true]}""" to "allOf[0] is true, where a schema object belongs: write {}.",
            """{"anyOf":[{"type":"string"},false]}""" to
                "anyOf[1] is false, where a schema object belongs: leave that entry out.",
            """{"type":"array","prefixItems":[true]}""" to
                "prefixItems[0] is true, where a schema object belongs: write {}.",
            """{"type":"array","items":{"type":"object","properties":{"n":true}}}""" to
                "items.properties.n is true, where a schema object belongs: write {}.",
            """{"oneOf":[{"type":"string"},true]}""" to
                "oneOf[1] is true, where a schema object belongs: write {}.",
            // Below a property and below a member, as far down as the reader reads.
            """{"type":"object","properties":{"a":{"type":"object","properties":{"b":true}}}}""" to
                "properties.a.properties.b is true, where a schema object belongs: write {}.",
            """{"allOf":[{"type":"object","properties":{"n":false}}]}""" to
                "allOf[0].properties.n is false, where a schema object belongs: leave the property out.",
        )
        declared.forEach { (schema, expected) ->
            assertThrows<IllegalArgumentException> {
                SchemaIntrospector(javaClass.classLoader, mapOf(Money::class.java.name to schema)).complete(fragment())
            }.message.assert().describedAs(schema).isEqualTo(
                "The schema override of ${Money::class.java.name}: $expected",
            )
        }
        // A map's values may be a boolean: the reader takes `additionalProperties` of true or false.
        val closed = """{"type":"object","properties":{"note":{}},"additionalProperties":false}"""
        SchemaIntrospector(javaClass.classLoader, mapOf(Money::class.java.name to closed)).complete(fragment())
            .defs.assert().isNotEmpty()
    }

    @Test
    fun `a Java class's references should take null, and a property no creator takes should not be required`() {
        val java = fragment().let { fragment ->
            val aggregate = fragment.contexts.single().aggregates.single()
            val commands = listOf(CommandManifest("Ship", schema = schemaRef(JavaShipment::class.java.name)))
            fragment.copyWith(
                contexts = listOf(
                    fragment.contexts.single().copyWith(aggregates = listOf(aggregate.copyWith(commands = commands)))
                )
            )
        }
        val completed = introspector.complete(java)
        val shipment = defOf(completed, JavaShipment::class.java)
        shipment.containsKey("required").assert().isFalse()
        val properties = shipment["properties"] as Map<*, *>
        // A Java reference takes null whatever marks it (#7706); a Java list's items are described as never null.
        properties["carrier"].assert().isEqualTo(mapOf("type" to listOf("string", "null")))
        properties["parcels"].assert().isEqualTo(
            mapOf("type" to listOf("array", "null"), "items" to mapOf("type" to "integer", "format" to "int32")),
        )
        properties["address"].assert().isEqualTo(
            mapOf("anyOf" to listOf(mapOf("type" to "null"), mapOf("\$ref" to schemaRef("shop.JavaShipment.Address")))),
        )
        defOf(completed, JavaShipment.Address::class.java)["type"].assert().isEqualTo("object")
    }

    @Test
    fun `schemas already in the fragment should be kept`() {
        val known = fragment().copyWith(defs = mapOf(AddItem::class.java.name to mapOf("type" to "object")))
        val completed = introspector.complete(known)
        completed.defs[AddItem::class.java.name].assert().isEqualTo(mapOf("type" to "object"))
    }

    @Test
    fun `a state's non-null properties should be required, its nullable ones optional`() {
        val state = defOf(introspector.complete(fragment()), CartState::class.java)
        // id: a constructor parameter without a default; items: a property of the body, always written.
        (state["required"] as List<*>).assert().containsExactlyInAnyOrder("id", "items")
        (state["properties"] as Map<*, *>)["owner"].assert().isEqualTo(mapOf("type" to listOf("string", "null")))
    }

    @Description("A shipment of the order")
    @Summary("Shipment")
    data class Ship(val carrier: String)

    @Summary("  Shipped  ")
    data class Shipped(val carrier: String)

    @Description(" ")
    data class Track(val carrier: String)

    /** Its KDoc is the compiler's to read: the fragment entry carries what it says. */
    data class Deliver(val carrier: String)

    @Test
    fun `schemas should be described by their annotations, and commands and events by their entries`() {
        val aggregate = fragment().contexts.single().aggregates.single().copyWith(
            commands = listOf(
                CommandManifest("Ship", schema = schemaRef(Ship::class.java.name)),
                CommandManifest("Track", schema = schemaRef(Track::class.java.name)),
                CommandManifest("Deliver", schema = schemaRef(Deliver::class.java.name), description = "Delivers."),
            ),
            events = listOf(EventManifest("Shipped", schema = schemaRef(Shipped::class.java.name))),
        )
        val fragment = fragment().copyWith(contexts = listOf(ContextManifest("shop", aggregates = listOf(aggregate))))
        val completed = introspector.complete(fragment)
        defOf(completed, Ship::class.java)["description"].assert().isEqualTo("A shipment of the order")
        defOf(completed, Ship::class.java)["title"].assert().isEqualTo("Shipment")
        // A summary is the title, and no description in its place (#7262).
        defOf(completed, Shipped::class.java)["title"].assert().isEqualTo("Shipped")
        defOf(completed, Shipped::class.java).containsKey("description").assert().isFalse()
        defOf(completed, Track::class.java).containsKey("description").assert().isFalse()
        defOf(completed, Deliver::class.java)["description"].assert().isEqualTo("Delivers.")
        defOf(completed, CartState::class.java).containsKey("description").assert().isFalse()
    }

    @Test
    fun `the body of each lifecycle command an aggregate lists should be a definition keyed by its name`() {
        val aggregate = fragment().contexts.single().aggregates.single()
            .let { cart ->
                cart.copyWith(
                    commands = cart.commands + (Lifecycle.COMMANDS.keys.sorted() + "wow.lifecycle.Unknown").map {
                        SystemCommands.lifecycle("shop", cart.name, it)
                    },
                )
            }
        val fragment = fragment().copyWith(contexts = listOf(ContextManifest("shop", aggregates = listOf(aggregate))))
        val defs = introspector.complete(fragment).defs
        val lifecycleKeys = defs.keys.filter { it.startsWith("wow.") }
        lifecycleKeys.assert().containsExactlyInAnyOrder(*Lifecycle.COMMANDS.keys.toTypedArray())
        defs[Lifecycle.TRANSFER_OWNER].assert().isEqualTo(
            mapOf(
                "type" to "object",
                "properties" to mapOf("ownerId" to mapOf("type" to "string")),
                "required" to listOf("ownerId"),
                "description" to "Gives the aggregate to the owner ownerId.",
                "x-wow-class" to Lifecycle.COMMANDS.getValue(Lifecycle.TRANSFER_OWNER).name,
            ),
        )
        (defs[Lifecycle.DELETE_AGGREGATE] as Map<*, *>)["type"].assert().isEqualTo("object")
        // A body the fragment already holds is kept.
        val known = fragment.copyWith(defs = mapOf(Lifecycle.DELETE_AGGREGATE to mapOf("type" to "object")))
        introspector.complete(known).defs[Lifecycle.DELETE_AGGREGATE].assert().isEqualTo(mapOf("type" to "object"))
    }

    @Test
    fun `the Manifest should name the snapshot rebuild as the operator's command is named`() {
        SystemCommands.REBUILD_SNAPSHOT.assert().isEqualTo(SnapshotRebuilds.REBUILD_SNAPSHOT)
    }

    @Test
    fun `the Manifest should list the system commands a contract lists, the job group but the timer's tick`() {
        // :manifest sees no :spi, so its names are pinned to the registry here.
        SystemCommands.JOBS.toSet().assert()
            .isEqualTo(SystemCommandGroups.Group.JOB.commands.keys - ScheduleJobs.TICK_JOB)
        (Lifecycle.COMMANDS.keys + SystemCommands.REBUILD_SNAPSHOT + SystemCommands.JOBS).assert()
            .isEqualTo(SystemCommandGroups.LISTED_BY_A_CONTRACT.names - ScheduleJobs.TICK_JOB)
    }

    @Test
    fun `the bodies of the snapshot rebuild and the job commands should be definitions keyed by their names`() {
        val aggregate = fragment().contexts.single().aggregates.single()
            .let { cart -> cart.copyWith(commands = cart.commands + SystemCommands.rebuild("shop", cart.name)) }
        val context = ContextManifest("shop", aggregates = listOf(aggregate), commands = SystemCommands.jobs("shop"))
        val defs = introspector.complete(fragment().copyWith(contexts = listOf(context))).defs
        defs.keys.filter { it.startsWith("wow.") }.assert()
            .containsExactlyInAnyOrder(
                SystemCommands.REBUILD_SNAPSHOT,
                *SystemCommands.JOBS.toTypedArray(),
                "wow.schedule.JobRule",
                "wow.schedule.Misfire",
            )
        (defs[SystemCommands.REBUILD_SNAPSHOT] as Map<*, *>)["required"].assert().isEqualTo(listOf("ids"))
    }

    /** A state of every value a plain JSON type does not tell apart. */
    class WireState(val id: String) {
        var count: Int = 0
        var small: Short = 0
        var big: Long = 0
        var ratio: Float = 0f
        var exact: Double = 0.0
        var amount: BigDecimal = BigDecimal.ZERO
        var huge: BigInteger = BigInteger.ZERO
        var at: Instant = Instant.EPOCH
        var offsetAt: OffsetDateTime? = null
        var localAt: LocalDateTime? = null
        var day: LocalDate? = null
        var clock: LocalTime? = null
        var lasting: Duration? = null
        var uuid: UUID? = null
        var codes: Set<String> = emptySet()
        var color: Color = Color.RED
        var tag: Tag? = null
        var initial: Char = 'a'
    }

    @Test
    fun `a schema should say the format, the set and the class its JSON type does not`() {
        val fragment = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "wire",
                    aggregates = listOf(
                        AggregateManifest(name = "wire", state = StateManifest(schemaRef(WireState::class.java.name))),
                    ),
                ),
            ),
        )
        val completed = introspector.complete(fragment)
        val state = defOf(completed, WireState::class.java)
        state["x-wow-class"].assert().isEqualTo(WireState::class.java.name)
        val properties = state["properties"] as Map<*, *>

        @Suppress("UNCHECKED_CAST")
        fun property(name: String) = properties[name] as Map<String, Any?>
        mapOf(
            "count" to "int32",
            "small" to "int32",
            "big" to "int64",
            "ratio" to "float",
            "amount" to "decimal",
            "huge" to "bigint",
            "at" to "date-time",
            "offsetAt" to "date-time",
            "day" to "date",
            "lasting" to "duration",
            "uuid" to "uuid",
        ).forEach { (name, format) -> property(name)["format"].assert().describedAs(name).isEqualTo(format) }
        property("exact").assert().isEqualTo(mapOf("type" to "number"))
        // The class is named where the type and the format do not name it.
        listOf("count", "big", "ratio", "amount", "huge", "at", "day", "lasting", "uuid", "codes").forEach {
            property(it).assert().describedAs(it).doesNotContainKey("x-wow-class")
        }
        mapOf(
            "small" to "java.lang.Short",
            "offsetAt" to "java.time.OffsetDateTime",
            "localAt" to "java.time.LocalDateTime",
            "clock" to "java.time.LocalTime",
            "initial" to "java.lang.Character",
        ).forEach { (name, type) -> property(name)["x-wow-class"].assert().describedAs(name).isEqualTo(type) }
        property("tag").assert().isEqualTo(
            mapOf(
                "anyOf" to listOf(
                    mapOf("type" to "null"),
                    mapOf("\$ref" to schemaRef("wire.SchemaIntrospectorTest.Tag")),
                ),
            ),
        )
        defOf(completed, Tag::class.java)["x-wow-class"].assert().isEqualTo(Tag::class.java.name)
        property("codes").assert().isEqualTo(
            mapOf("type" to "array", "items" to mapOf("type" to "string"), "uniqueItems" to true),
        )
        property("color").assert().isEqualTo(mapOf("\$ref" to schemaRef("wire.SchemaIntrospectorTest.Color")))
        defOf(completed, Color::class.java).assert().isEqualTo(
            mapOf("type" to "string", "enum" to listOf("RED", "GREEN"), "x-wow-class" to Color::class.java.name),
        )
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(Shape.Circle::class, name = "circle"),
        JsonSubTypes.Type(Shape.Square::class, name = "square"),
    )
    sealed interface Shape {
        data class Circle(val radius: Int) : Shape

        data class Square(val side: Int) : Shape
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    @JsonSubTypes(JsonSubTypes.Type(Card::class, name = "card"), JsonSubTypes.Type(Transfer::class, name = "transfer"))
    interface Payment

    data class Card(val last4: String) : Payment

    data class Transfer(val iban: String) : Payment

    class PlanState(val id: String) {
        var main: Shape = Shape.Circle(1)
        var spare: Shape? = null
        var shapes: List<Shape> = emptyList()
        var payment: Payment? = null
    }

    /** A command's Jakarta constraints, as an api module writes them on its fields (`@field:`). */
    data class Constrained(
        @field:NotBlank val name: String,
        @field:Positive val price: BigDecimal,
        @field:Min(1) @field:Max(9) val count: Int,
        @field:Size(min = 1, max = 3) val tags: List<String>,
        @field:Pattern(regexp = "^[a-z]+$") val code: String,
        @field:Email val email: String?,
        // A constraint decides no requiredness: the Kotlin type does, so this one stays optional and nullable.
        @field:NotNull val note: String? = null,
    )

    @Test
    fun `a member's Jakarta constraints should be the validation keywords of its schema, not its requiredness`() {
        val schema = defOf(stateFragment(Constrained::class.java).let(introspector::complete), Constrained::class.java)
        // Each property as text: a bound is a number of the generator's choosing, an Int or a BigDecimal.
        val properties = (schema["properties"] as Map<*, *>).mapValues { (_, property) ->
            (property as Map<*, *>).mapValues { it.value.toString() }
        }
        properties["name"].assert().isEqualTo(mapOf("type" to "string", "minLength" to "1"))
        properties["price"].assert()
            .isEqualTo(mapOf("type" to "number", "format" to "decimal", "exclusiveMinimum" to "0"))
        properties["count"].assert()
            .isEqualTo(mapOf("type" to "integer", "format" to "int32", "minimum" to "1", "maximum" to "9"))
        properties["tags"].assert()
            .isEqualTo(mapOf("type" to "array", "items" to "{type=string}", "minItems" to "1", "maxItems" to "3"))
        properties["code"].assert().isEqualTo(mapOf("type" to "string", "pattern" to "^[a-z]+$"))
        properties["email"].assert().isEqualTo(mapOf("type" to "[string, null]", "format" to "email"))
        properties["note"].assert().isEqualTo(mapOf("type" to "[string, null]"))
        (schema["required"] as List<*>).assert().containsExactlyInAnyOrder("name", "price", "count", "tags", "code")
    }

    @Test
    fun `a polymorphic type should be the definition of its subtypes, named by its base class`() {
        val completed = introspector.complete(stateFragment(PlanState::class.java))
        val shape = defOf(completed, Shape::class.java)
        shape["x-wow-class"].assert().isEqualTo(Shape::class.java.name)
        shape["x-wow-type-id"].assert().isEqualTo(mapOf("property" to "kind"))
        val shapeBranches = (shape["anyOf"] as List<*>).map {
            completed.defs.getValue(Manifest.schemaKey((it as Map<*, *>)["\$ref"] as String)) as Map<*, *>
        }
        // Each subtype in $defs carries its discriminator directly, without allOf.
        shapeBranches.map { it["x-wow-class"] }.assert()
            .containsExactly(Shape.Circle::class.java.name, Shape.Square::class.java.name)
        shapeBranches.map { alternative ->
            alternative.containsKey("allOf").assert().isFalse()
            ((alternative["properties"] as Map<*, *>)["kind"] as Map<*, *>)["const"]
        }.assert().containsExactly("circle", "square")
        // A property of it refers to its definition, nullable or in a list as any other.
        val properties = defOf(completed, PlanState::class.java)["properties"] as Map<*, *>
        val ref = mapOf("\$ref" to schemaRef("shop.SchemaIntrospectorTest.Shape"))
        properties["main"].assert().isEqualTo(ref)
        properties["spare"].assert().isEqualTo(mapOf("anyOf" to listOf(mapOf("type" to "null"), ref)))
        properties["shapes"].assert().isEqualTo(mapOf("type" to "array", "items" to ref))
        // An interface's subtypes alike, defined in $defs even when referred to once.
        val paymentRef = mapOf("\$ref" to schemaRef("shop.SchemaIntrospectorTest.Payment"))
        properties["payment"].assert().isEqualTo(mapOf("anyOf" to listOf(mapOf("type" to "null"), paymentRef)))
        val payment = defOf(completed, Payment::class.java)
        payment["x-wow-class"].assert().isEqualTo(Payment::class.java.name)
        payment["x-wow-type-id"].assert().isEqualTo(mapOf("property" to "type"))
        (payment["anyOf"] as List<*>).map {
            (
                completed.defs.getValue(
                    Manifest.schemaKey((it as Map<*, *>)["\$ref"] as String)
                ) as Map<*, *>
                )["x-wow-class"]
        }.assert().containsExactly(Card::class.java.name, Transfer::class.java.name)
    }

    open class BaseJsonNodeState(val extra: JsonNode)

    class SubJsonNodeState(extra: JsonNode) : BaseJsonNodeState(extra)

    @Test
    fun `a property schema override naming a nonexistent or inherited property should be refused by name`() {
        val sensitiveSchema =
            """{"type":"object","properties":{"cardNumber":{"type":"string","x-wow-sensitive":{"level":"confidential"}}}}"""
        val misspelledKey = "${BaseJsonNodeState::class.java.name}#extras"
        val misspelledFailure = assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(misspelledKey to sensitiveSchema),
            ).complete(stateFragment(BaseJsonNodeState::class.java))
        }
        misspelledFailure.message.assert().contains(misspelledKey)

        val subclassKey = "${SubJsonNodeState::class.java.name}#extra"
        val superclassKey = "${BaseJsonNodeState::class.java.name}#extra"
        val subclassFailure = assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(subclassKey to sensitiveSchema),
            ).complete(stateFragment(SubJsonNodeState::class.java))
        }
        subclassFailure.message.assert().contains(subclassKey, superclassKey)
    }

    @Test
    fun `a jar-contributed invalid property schema override should warn naming the jar instead of failing`(
        @TempDir dir: File,
    ) {
        val subclassKey = "${SubJsonNodeState::class.java.name}#extra"
        val superclassKey = "${BaseJsonNodeState::class.java.name}#extra"
        val jar = File(dir, "broken-api-1.0.0.jar")
        ZipOutputStream(jar.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry(SchemaOverrideResources.RESOURCE))
            zip.write(
                """{"format":1,"overrides":{"$subclassKey":{"type":"object"}}}""".toByteArray(Charsets.UTF_8),
            )
            zip.closeEntry()
        }
        val warnings = mutableListOf<String>()
        URLClassLoader(arrayOf(jar.toURI().toURL()), javaClass.classLoader).use { loader ->
            SchemaIntrospector(loader, emptyMap(), WrittenModels(), warnings::add)
                .complete(stateFragment(SubJsonNodeState::class.java))
        }
        warnings.any {
            it.contains(subclassKey) && it.contains(superclassKey) && it.contains("broken-api-1.0.0.jar")
        }.assert().isTrue()
    }
}
