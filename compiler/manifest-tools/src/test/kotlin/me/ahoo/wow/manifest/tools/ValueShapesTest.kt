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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.AnyGetterValues
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import java.util.Optional
import kotlin.reflect.KClass
import kotlin.reflect.full.primaryConstructor

/**
 * What Wow's JSON writes against what the schema marks, for each value type, a class Jackson writes as the value of one
 * member (a Kotlin value class, a `@JsonValue` member), held at each position (#7819): the generation stops, naming the
 * class and saying what to declare, or every path at which a `@Sensitive` value is written carries `x-wow-sensitive`
 * and every key and kind written is one the schema describes ([WrittenWalk]).
 *
 * A non-generic value class held as a property, nullable or computed is its member's type on the JVM, and is described
 * as it. Met as a type of its own (a container's element, a map's value, a type argument, a reference's referent, an
 * any-getter's value), a value type is declared or stops the generation, whatever its member's type ([SchemaOverrides]);
 * so does a generic value class held as a property, which the JVM holds as its type parameter's erasure. A schema the
 * module declares for the class stands, but not where the JVM keeps nothing of a generic value class's argument, which
 * is refused whatever is declared (#11049, [ErasedValueClassesTest]). An any-getter's values holding a sensitive value
 * are refused whatever their schema ([AnyGetterValues]).
 *
 * What builds holds what its schema requires, and reads back as itself (#11049): a schema of what is written is no use
 * to a service that reads another value from it.
 */
class ValueShapesTest {
    /** How a shape is used: a state's property, an event's or a command's. */
    private enum class Payload { STATE, EVENT, COMMAND }

    /**
     * A value type: its class, a value of it, whether the JVM holds a property of it as its member's type, the schemas
     * the module declares, whether it is described wherever it is held ([described]: a bean, a scalar), whether its value
     * holds a sensitive one, and the prefix of its fixtures' classes. Where it is [erased], the JVM keeps nothing of its
     * type argument.
     */
    private class Shape(
        val name: String,
        val type: Class<*>,
        val sample: () -> Any,
        val unboxed: Boolean,
        val declared: Map<String, String> = emptyMap(),
        val described: Boolean = false,
        val sensitive: Boolean = true,
        val fixture: String = type.name,
        val stopsOn: Class<*> = type,
        val erased: Set<Position> = emptySet(),
    )

    /** Where a value type is held: the suffix of the fixture's class (`Vs<Shape><suffix>`), and its payload. */
    private enum class Position(val label: String, val suffix: String, val payload: Payload = Payload.STATE) {
        PROPERTY("a property", "Property"),
        NULLABLE("a nullable property", "Nullable"),
        COMPUTED("a computed property", "Computed"),
        LIST("a list's element", "List"),
        SET("a set's element", "Set"),
        ARRAY("an array's element", "Array"),
        MAP_VALUE("a map's value", "MapValue"),
        NULLABLE_ELEMENT("a list's nullable element", "NullableElement"),
        TYPE_ARGUMENT("a type argument, Page<X>", "TypeArgument"),
        REFERENCE("an Optional's referent", "Reference"),
        EVENT_PROPERTY("an event's property", "Property", Payload.EVENT),
        EVENT_LIST("an event's list", "List", Payload.EVENT),
        COMMAND_PROPERTY("a command's property", "Property", Payload.COMMAND),
        COMMAND_LIST("a command's list", "List", Payload.COMMAND),
        ANY_GETTER("an any-getter's value", "Extras"),
        ;

        /** Whether the JVM holds a non-generic value class here as its member's type. */
        val unboxes: Boolean get() = suffix in setOf("Property", "Nullable", "Computed")

        /** Whether what is written here is read back: a computed property's and an any-getter's values are not. */
        val read: Boolean get() = this != COMPUTED && this != ANY_GETTER
    }

    /** Where a generic value class is held as what it holds, its argument erased; [nullable] where that one is too. */
    private fun erased(nullable: Boolean = false): Set<Position> =
        setOf(Position.PROPERTY, Position.EVENT_PROPERTY, Position.COMMAND_PROPERTY) +
            listOf(Position.NULLABLE).filter { nullable }

    private val shapes = listOf(
        Shape("a value class over a class", VsHolder::class.java, { VsHolder(vsCard()) }, unboxed = true),
        Shape(
            "a value class over a class with a nested sensitive property",
            VsWallet::class.java,
            { VsWallet(ExtraWallet("w", vsCard())) },
            unboxed = true,
        ),
        Shape("a value class over a list of cards", VsCards::class.java, { VsCards(listOf(vsCard())) }, unboxed = true),
        Shape(
            "a value class over a map of cards",
            VsCardMap::class.java,
            { VsCardMap(mapOf("a" to vsCard())) },
            unboxed = true,
        ),
        Shape(
            "a value class over a reference",
            VsCardRef::class.java,
            { VsCardRef(Optional.of(vsCard())) },
            unboxed = true,
        ),
        Shape(
            "a generic value class, VsBox<Card>",
            VsBox::class.java,
            { VsBox(vsCard()) },
            unboxed = false,
            erased = erased(),
        ),
        Shape("a value class of a value class", VsTwice::class.java, { VsTwice(VsHolder(vsCard())) }, unboxed = true),
        Shape(
            "@JsonValue on a getter, returning a class",
            VsValued::class.java,
            { VsValued(vsCard()) },
            unboxed = false,
        ),
        Shape(
            "@JsonValue on a field, a class",
            VsFieldValued::class.java,
            { VsFieldValued(vsCard()) },
            unboxed = false,
        ),
        Shape(
            "@JsonValue on an interface's getter, returning a class",
            VsInterfaceValued::class.java,
            { VsInterfaceValued(vsCard()) },
            unboxed = false,
        ),
        Shape(
            "@JsonValue returning a list",
            VsListValued::class.java,
            { VsListValued(listOf(vsCard())) },
            unboxed = false,
        ),
        Shape(
            "@JsonValue returning a map",
            VsMapValued::class.java,
            { VsMapValued(mapOf("a" to vsCard())) },
            unboxed = false,
        ),
        Shape(
            "@JsonValue returning a string",
            VsText::class.java,
            { VsText(SENSITIVE) },
            unboxed = false,
            described = true,
        ),
        Shape(
            "@JsonValue returning a string, its schema declared",
            VsText::class.java,
            { VsText(SENSITIVE) },
            unboxed = false,
            declared = mapOf(VsText::class.java.name to """{"type":"string"}"""),
        ),
        Shape(
            "a value class over a class, its schema declared",
            VsHolder::class.java,
            { VsHolder(vsCard()) },
            unboxed = true,
            declared = mapOf(VsHolder::class.java.name to CARD_SCHEMA),
        ),
        // What the rule does not stop: a bean, and value types the JVM holds as what is written.
        Shape(
            "@JsonValue(false), a bean",
            VsDisabled::class.java,
            { VsDisabled(vsCard(), "n") },
            unboxed = false,
            described = true,
        ),
        Shape(
            "a subclass disabling the @JsonValue it inherits, a bean",
            VsDisabledSub::class.java,
            { VsDisabledSub(vsCard(), "n") },
            unboxed = false,
            described = true,
        ),
        Shape(
            "a bounded generic value class, VsBound<Card>",
            VsBound::class.java,
            { VsBound(vsCard()) },
            unboxed = true,
        ),
        Shape("a sensitive value class over a string", VsCode::class.java, { VsCode(SENSITIVE) }, unboxed = true),
        Shape(
            "a sensitive value class over a string, its schema declared",
            VsCode::class.java,
            { VsCode(SENSITIVE) },
            unboxed = true,
            declared = mapOf(VsCode::class.java.name to """{"type":"string"}"""),
        ),
        Shape(
            "a value class over a sealed type",
            VsMediumHolder::class.java,
            { VsMediumHolder(ExtraMedium.Wired(vsCard())) },
            unboxed = true,
        ),
        Shape(
            "a value class over a sealed type, its schema declared",
            VsMediumHolder::class.java,
            { VsMediumHolder(ExtraMedium.Wired(vsCard())) },
            unboxed = true,
            declared = mapOf(VsMediumHolder::class.java.name to WIRED_SCHEMA),
        ),
        Shape(
            "a value class as a sealed type's subtype",
            VsSealedValue::class.java,
            { VsSealedCard(vsCard()) },
            unboxed = false,
            stopsOn = VsSealedCard::class.java,
        ),
        // Its nullable form is held as the list as well, a reference.
        Shape(
            "a generic value class over List<T>",
            VsIds::class.java,
            { VsIds(listOf(vsCard())) },
            unboxed = true,
            erased = erased(nullable = true),
        ),
        Shape(
            "a generic value class of two parameters, VsPair<String, Card>",
            VsPair::class.java,
            { VsPair<String, ExtraCard>(vsCard()) },
            unboxed = false,
            erased = erased(),
        ),
        Shape(
            "a generic value class of an out parameter",
            VsOut::class.java,
            { VsOut(vsCard()) },
            unboxed = false,
            erased = erased(),
        ),
        Shape(
            "a generic value class nested, VsBox<VsBox<Card>>",
            VsBox::class.java,
            { VsBox(VsBox(vsCard())) },
            unboxed = false,
            fixture = "${VsBox::class.java.packageName}.VsNestedBox",
            // Kotlin's signature of the nullable one is `VsBox<Object>`: what the inner one, unboxed, holds.
            erased = erased(nullable = true),
        ),
        // What the rule reaches beyond the issue.
        Shape("a value class with a @JsonValue function", VsRawValued::class.java, { VsRawValued("h") }, false),
        Shape(
            "a value class with a @JsonValue function, its schema declared",
            VsRawValued::class.java,
            { VsRawValued("h") },
            unboxed = false,
            declared = mapOf(VsRawValued::class.java.name to CARD_SCHEMA),
        ),
        Shape("an enumeration whose @JsonValue returns a class", VsCardKind::class.java, { VsCardKind.ONE }, false),
        Shape(
            "an enumeration whose @JsonValue returns a class, its schema declared",
            VsCardKind::class.java,
            { VsCardKind.ONE },
            unboxed = false,
            declared = mapOf(VsCardKind::class.java.name to CARD_SCHEMA),
        ),
        Shape(
            "an enumeration whose @JsonValue returns a string",
            VsWordKind::class.java,
            { VsWordKind.ONE },
            unboxed = false,
            described = true,
            sensitive = false,
        ),
        Shape(
            "@JsonValue beside another property",
            VsValuedBeside::class.java,
            { VsValuedBeside(vsCard(), "n") },
            unboxed = false,
        ),
        Shape("@JsonValue inherited", VsValuedSub::class.java, { VsValuedSub(vsCard(), "n") }, unboxed = false),
        Shape("@JsonValue on a Java record", JavaCardRecord::class.java, { JavaCardRecord(vsCard()) }, unboxed = false),
        Shape("@JsonValue returning Any", VsValuedAny::class.java, { VsValuedAny(vsCard()) }, unboxed = false),
        Shape(
            "@JsonValue returning an interface",
            VsValuedMedium::class.java,
            { VsValuedMedium(ExtraMedium.Wired(vsCard())) },
            unboxed = false,
        ),
        Shape("@JsonValue returning its type parameter", VsValuedT::class.java, { VsValuedT(vsCard()) }, false),
    )

    @TestFactory
    fun `each value type at each position stops the generation, or every sensitive value written is marked`() =
        shapes.flatMap { shape ->
            Position.entries.map { position ->
                DynamicTest.dynamicTest("${shape.name}, as ${position.label}") { check(shape, position) }
            }
        }

    @Test
    fun `a value type met as a type of its own stops the generation, naming its member and what to declare`() {
        val holder = VsHolder::class.java.name
        refusal(VsHolderList::class.java).assert().isEqualTo(
            "Jackson writes $holder as the value of its member $holder.card, a ${ExtraCard::class.java.name}, not as " +
                "its own properties or constants, so its schema would not be what is written: declare it in wow { " +
                "schemaOverrides.put(\"$holder\", \"<JSON Schema>\") }, the schema of what $holder.card writes, each " +
                "@Sensitive value it holds marked (x-wow-sensitive), and give it a reader, or hold " +
                "${ExtraCard::class.java.name} itself.",
        )
        // An enumeration whose @JsonValue writes a class, ahead of the description of its constants as strings.
        val kind = VsCardKind::class.java.name
        refusal(VsCardKindProperty::class.java).assert()
            .contains("Jackson writes $kind as the value of its member $kind.card")
        val valued = VsValued::class.java.name
        refusal(VsValuedProperty::class.java).assert()
            .contains("Jackson writes $valued as the value of its member $valued.card")
        // A Java class, its member's type named by its JVM type, no Kotlin property typing it.
        refusal(VsJavaValuedProperty::class.java).assert().contains(
            "Jackson writes ${JavaCardValue::class.java.name} as the value of its member ${JavaCardValue::class.java.name}" +
                ".card(), a ${ExtraCard::class.java.name}, not as its own properties",
        )
        // An interface held as itself, which the check of a class written as no object does not ask, whatever it returns.
        listOf(
            VsValuedModelProperty::class.java to VsValuedModel::class.java,
            VsTextModelProperty::class.java to VsTextModel::class.java,
        ).forEach { (state, model) ->
            refusal(state).assert().contains("Jackson writes ${model.name} as the value of its member ${model.name}.")
        }
    }

    /** Nothing the module declares lets it through: what is written is read back as a map, not as a card (#11049). */
    @Test
    fun `a generic value class held as a property of a class of the application is refused, its schema declared or not`() {
        val box = VsBox::class.java.name
        listOf(
            VsBoxProperty::class.java,
            // Through a value class, and of a list of cards.
            VsBoxedProperty::class.java,
            VsBoxListProperty::class.java,
            // Of a Java value type that writes a card.
            VsBoxJavaProperty::class.java,
        ).forEach { type ->
            listOf(emptyMap(), mapOf(box to CARD_SCHEMA), mapOf("${type.name}#v" to CARD_SCHEMA)).forEach { declared ->
                (outcomeOf(type, Payload.STATE, declared) as? String).assert()
                    .describedAs("${type.simpleName}, $declared").isNotNull()
                    .contains("${type.name}#v", box, NOT_OVERRIDABLE)
            }
        }
        // With a type parameter of the class that holds it, which may be one: here it is a string, so it is declared.
        refusal(VsBoxPageProperty::class.java).assert().contains("${VsBoxPage::class.java.name}#box", "$box.value")
    }

    @Test
    fun `a value class held as a property that Jackson writes by its @JsonValue function stops the generation`() {
        val raw = VsRawValued::class.java.name
        refusal(VsRawValuedProperty::class.java).assert().isEqualTo(
            "Wow's JSON writes ${VsRawValuedProperty::class.java.name}#v, a $raw, as the value of its @JsonValue " +
                "member $raw.card(), a ${ExtraCard::class.java.name}, where the JVM holds the value class's property, " +
                "a java.lang.String, so its schema would not be what is written: declare it in wow { " +
                "schemaOverrides.put(\"${VsRawValuedProperty::class.java.name}#v\", \"<JSON Schema>\") } or declare " +
                "it in wow { schemaOverrides.put(\"$raw\", \"<JSON Schema>\") }, the schema of what $raw.card() " +
                "writes, each @Sensitive value it holds marked (x-wow-sensitive), and give it a reader, or hold " +
                "${ExtraCard::class.java.name} itself.",
        )
    }

    @Test
    fun `a generic value class of platform classes alone is any value`() {
        val read = propertiesOf(VsBoxPlatformProperty::class.java)
        listOf("text", "number", "flag", "texts", "byName", "any", "kinds").map(read)
            .assert().containsOnly(emptyMap<String, Any?>())
        // Only written, whatever its argument is.
        val computed = propertiesOf(VsBoxComputedProperty::class.java)
        listOf("texts", "kind", "boxes", "texts2", "tree", "stars", "phantom").map(computed)
            .assert().containsOnly(mapOf("readOnly" to true))
        readBack(
            VsBoxPlatformProperty(
                sku = "s",
                text = VsBox("t"),
                number = VsBox(1),
                flag = VsBox(true),
                texts = VsBox(listOf("t")),
                byName = VsBox(mapOf("a" to listOf(1))),
                any = VsBox("t"),
                kinds = VsBox(listOf("t", 1, null)),
                anything = "t",
                page = Page("t", listOf(1), mapOf("a" to true)),
            ),
        ).assert().isNull()
    }

    private fun propertiesOf(type: Class<*>): (String) -> Any? {
        val described = SchemaIntrospectorFixtures.defOf(complete(type, Payload.STATE, emptyMap()), type)
        return (described["properties"] as Map<*, *>)::get
    }

    /** A value type stopped until its schema is declared reads back once it is: the way out the message names works. */
    @TestFactory
    fun `each value class whose schema must be declared reads back once it is`() = shapes
        .filter { it.declared.isEmpty() && it.stopsOn.isReadBack() }
        // Those with a row of their schema declared are read back there.
        .filter { shape -> shapes.none { it.type == shape.type && it.declared.isNotEmpty() } }
        .flatMap { shape ->
            Position.entries.filter { it.read && stops(shape, it) && it !in shape.erased }.map { position ->
                DynamicTest.dynamicTest("${shape.name}, as ${position.label}") {
                    val type = Class.forName("${shape.fixture}${position.suffix}", false, javaClass.classLoader)
                    val declared = mapOf(shape.stopsOn.name to "{}")
                    outcomeOf(type, position.payload, declared).assert().isInstanceOf(Manifest::class.java)
                    readBack(sampleOf(type, position, shape.sample())).assert().isNull()
                }
            }
        }

    /** A value type unwrapped: a state, the value type, the class that unwraps it, and where the state writes it. */
    private class Unwrapped(
        val sample: Any,
        val value: Class<*>,
        val owner: Class<*> = sample.javaClass,
        val at: String = "/v",
    )

    @TestFactory
    fun `a value type unwrapped stops the generation, Jackson writing it under the property's name`() = listOf(
        Unwrapped(VsUnwrappedHolder("s", VsHolder(vsCard())), VsHolder::class.java),
        Unwrapped(VsUnwrappedBox("s"), VsBox::class.java),
        Unwrapped(VsUnwrappedValued("s", VsValued(vsCard())), VsValued::class.java),
        Unwrapped(VsUnwrappedGetter("s", VsValued(vsCard())), VsValued::class.java),
        Unwrapped(JavaUnwrappedValued("s", JavaCardValue(vsCard())), JavaCardValue::class.java),
        Unwrapped(
            VsUnwrappedPageProperty("s", VsUnwrappedPage("p", VsValued(vsCard()))),
            VsValued::class.java,
            owner = VsUnwrappedPage::class.java,
            at = "/page/v",
        ),
    ).map { row ->
        DynamicTest.dynamicTest(row.sample.javaClass.simpleName) {
            // What Jackson writes: the value type whole, under the property's name.
            val written = StateJson.mapper.valueToTree<JsonNode>(row.sample)
            written.at("${row.at}/number").asString().assert().isEqualTo(SENSITIVE)
            val outcome = outcomeOf(row.sample.javaClass, Payload.STATE, emptyMap())
            val found = (outcome as? Manifest)?.let { problemsOf(it, row.sample) }
            (outcome as? String).assert().describedAs("generated, not stopped: $found").isNotNull()
                .contains("${row.owner.name}#v", row.value.name, "@JsonUnwrapped")
        }
    }

    @Test
    fun `enumerations of scalar values, a value class's @JsonValue of its own type and disabled @JsonValue are described`() {
        // Not stopped: an enumeration of numbers is a scalar, which the Jackson module describes (as a string).
        complete(VsCountKindProperty::class.java, Payload.STATE, emptyMap()).defs.assert()
            .containsKey("shop.plan")
        val sample = VsScalarsProperty(
            "s",
            VsKindKind.ONE,
            VsTextValued("t"),
            VsFieldDisabled(vsCard(), "n"),
            VsModelDisabled(vsCard(), "n"),
        )
        problemsOf(complete(VsScalarsProperty::class.java, Payload.STATE, emptyMap()), sample).assert().isEmpty()
    }

    private fun refusal(type: Class<*>): String =
        assertThrows<IllegalStateException> { complete(type, Payload.STATE, emptyMap()) }.message.orEmpty()

    /**
     * Whether the generation stops on [shape] at [position]: an any-getter's sensitive values always; a declared
     * schema, a bean or a scalar never; else wherever the JVM does not hold a property of it as its member's type, or
     * keeps nothing of its argument.
     */
    private fun stops(shape: Shape, position: Position): Boolean = when {
        position == Position.ANY_GETTER -> shape.sensitive
        shape.described || shape.declared.isNotEmpty() -> false
        position in shape.erased -> true
        else -> !(shape.unboxed && position.unboxes)
    }

    private fun check(shape: Shape, position: Position) {
        val type = Class.forName("${shape.fixture}${position.suffix}", false, javaClass.classLoader)
        val outcome = outcomeOf(type, position.payload, shape.declared)
        if (stops(shape, position)) {
            // Generated where it should stop: what is written against what that schema says, for the failure.
            val found = (outcome as? Manifest)?.let { problemsOf(it, sampleOf(type, position, shape.sample())) }
            val stopped = (outcome as? String).assert().describedAs("generated, not stopped: $found").isNotNull()
            when (position) {
                Position.ANY_GETTER -> stopped.contains("${type.name}'s any-getter extras")
                in shape.erased -> stopped.contains("${type.name}#v", shape.type.name, NOT_OVERRIDABLE)
                else -> stopped.contains(shape.stopsOn.name, "schemaOverrides.put(")
            }
            return
        }
        val manifest = outcome as? Manifest ?: throw AssertionError("stopped: $outcome")
        val sample = sampleOf(type, position, shape.sample())
        problemsOf(manifest, sample).assert().isEmpty()
        unwritten(manifest, sample).assert().isEmpty()
        if (position.read && shape.type.isReadBack()) readBack(sample).assert().isNull()
    }

    /** Whether Wow answers for reading it back: a value class, not a class whose own `@JsonValue` is its author's. */
    private fun Class<*>.isReadBack(): Boolean = isAnnotationPresent(JvmInline::class.java)

    /** Where [sample], written by Wow's JSON and read back as its class, is another value; null when it is not. */
    private fun readBack(sample: Any): String? {
        val written = StateJson.mapper.writeValueAsString(sample)
        val read = try {
            StateJson.mapper.readValue(written, sample.javaClass)
        } catch (failure: JacksonException) {
            return "$written does not read back: ${failure.message}"
        }
        return Differences.between(sample, read)?.let { "$written reads back as another value: $it" }
    }

    /** The properties [manifest]'s schema of [sample]'s class requires that Wow's JSON does not write of it. */
    private fun unwritten(manifest: Manifest, sample: Any): List<String> {
        val schema = SchemaIntrospectorFixtures.defOf(manifest, sample.javaClass)
        val written = StateJson.mapper.valueToTree<JsonNode>(sample)
        return unwritten(written, schema, path = "") { manifest.defs[Manifest.schemaKey(it)] as Map<*, *> }
    }

    /** The same of [written] against [schema] at [path], each `$ref` resolved by [def]; one whole alternative does. */
    private fun unwritten(
        written: JsonNode,
        schema: Map<*, *>,
        path: String,
        def: (String) -> Map<*, *>,
    ): List<String> {
        (schema["\$ref"] as? String)?.let { return unwritten(written, def(it), path, def) }
        ((schema["anyOf"] ?: schema["oneOf"]) as? List<*>)?.let { branches ->
            val missing = branches.map { unwritten(written, it as Map<*, *>, path, def) }
            return if (missing.any { it.isEmpty() }) emptyList() else listOf(missing.joinToString(" or "))
        }
        val all = (schema["allOf"] as? List<*>).orEmpty().flatMap { unwritten(written, it as Map<*, *>, path, def) }
        if (written.isArray) {
            val items = schema["items"] as? Map<*, *> ?: return all
            return all + written.flatMap { unwritten(it, items, "$path[]", def) }
        }
        val required = (schema["required"] as? List<*>).orEmpty().map { it as String }
        val missing = if (written.isObject) required.filter { !written.has(it) }.map { "$path.$it" } else emptyList()
        val properties = schema["properties"] as? Map<*, *> ?: emptyMap<String, Any?>()
        return all + missing + written.properties().flatMap { (name, value) ->
            val child = properties[name] ?: schema["additionalProperties"] as? Map<*, *>
            (child as? Map<*, *>)?.let { unwritten(value, it, "$path.$name", def) }.orEmpty()
        }
    }

    /** The Manifest of [type] as [payload], with the schemas [declared], or the message the generation stops with. */
    private fun outcomeOf(type: Class<*>, payload: Payload, declared: Map<String, String>): Any = try {
        complete(type, payload, declared)
    } catch (stopped: IllegalStateException) {
        stopped.message.orEmpty()
    }

    /** What [sample], written by Wow's JSON, meets against [manifest]'s schema of its class. */
    private fun problemsOf(manifest: Manifest, sample: Any): List<String> {
        val written = StateJson.mapper.valueToTree<JsonNode>(sample)
        val walk = WrittenWalk(manifest, SENSITIVE)
        walk.walk(written, SchemaIntrospectorFixtures.defOf(manifest, sample.javaClass), "", marked = false)
        return walk.problems
    }

    /** An instance of [type], the fixture of [position], holding [value] as the position holds it. */
    private fun sampleOf(type: Class<*>, position: Position, value: Any): Any {
        val constructor = type.kotlin.primaryConstructor!!
        val held: Any = when (position.suffix) {
            "Computed", "Extras" -> return constructor.call("s")
            "List" -> listOf(value)
            "Set" -> setOf(value)
            "Array" -> {
                // The array's own component class, which a subtype's value is not.
                val element = constructor.parameters[1].type.arguments.single().type!!.classifier as KClass<*>
                java.lang.reflect.Array.newInstance(element.java, 1).also { java.lang.reflect.Array.set(it, 0, value) }
            }
            "MapValue" -> mapOf("a" to value)
            "NullableElement" -> listOf(value, null)
            "TypeArgument" -> Page(value, listOf(value), mapOf("a" to value))
            "Reference" -> Optional.of(value)
            else -> value
        }
        return constructor.call("s", held)
    }

    private fun complete(type: Class<*>, payload: Payload, declared: Map<String, String>): Manifest {
        val fragment = when (payload) {
            Payload.STATE -> stateFragment(type)
            Payload.EVENT -> fragmentOf(events = listOf(EventManifest("Noted", schema = schemaRef(type.name))))
            Payload.COMMAND -> fragmentOf(commands = listOf(CommandManifest("Note", schema = schemaRef(type.name))))
        }
        return SchemaIntrospector(javaClass.classLoader, declared).complete(fragment)
    }

    private fun fragmentOf(events: List<EventManifest> = emptyList(), commands: List<CommandManifest> = emptyList()) =
        Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            "plan",
                            state = StateManifest(schemaRef(ExtraPlain::class.java.name)),
                            events = events,
                            commands = commands,
                        ),
                    ),
                ),
            ),
        )

    private companion object {
        /** What the refusal of an erased type argument says ([ErasedValueClassesTest]). */
        const val NOT_OVERRIDABLE = "no schema override lets it through"

        /** What Wow's JSON writes of a medium of a card, its type id and its card, marked. */
        const val WIRED_SCHEMA = """{"type":"object","properties":{"kind":{"type":"string"},"card":{"type":"object",""" +
            """"properties":{"holder":{"type":"string"},"number":{"type":"string",""" +
            """"x-wow-sensitive":{"level":"confidential"}}},"required":["holder","number"]}},""" +
            """"required":["kind","card"]}"""

        /** A card's schema, as a module declares it for a value class over a card: what Wow's JSON writes, marked. */
        const val CARD_SCHEMA = """{"type":"object","properties":{"holder":{"type":"string"},""" +
            """"number":{"type":"string","x-wow-sensitive":{"level":"confidential"}}},"required":["holder","number"]}"""
    }
}
