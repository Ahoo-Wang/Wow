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
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode
import java.util.Optional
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
 * module declares for the class stands. An any-getter's values holding a sensitive value are refused whatever their
 * schema ([AnyGetterValues]).
 */
class ValueShapesTest {
    /** How a shape is used: a state's property, an event's or a command's. */
    private enum class Payload { STATE, EVENT, COMMAND }

    /** A value type: its class, a value of it, whether the JVM holds a property of it as its member's type. */
    private class Shape(
        val name: String,
        val type: Class<*>,
        val sample: () -> Any,
        val unboxed: Boolean,
        val declared: Map<String, String> = emptyMap(),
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
    }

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
        Shape("a generic value class, VsBox<Card>", VsBox::class.java, { VsBox(vsCard()) }, unboxed = false),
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
        Shape("@JsonValue returning a string", VsText::class.java, { VsText(SENSITIVE) }, unboxed = false),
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
        refusal(VsHolderList::class.java).assert().isEqualTo(
            "Jackson writes ${VsHolder::class.java.name} as the value of its member ${VsHolder::class.java.name}.card, " +
                "a ${ExtraCard::class.java.name}, not as an object of its own properties, so its schema would not be " +
                "what is written: declare it in wow { schemaOverrides.put(\"${VsHolder::class.java.name}\", " +
                "\"<JSON Schema>\") }, or hold ${ExtraCard::class.java.name} itself.",
        )
        val valued = VsValued::class.java.name
        refusal(VsValuedProperty::class.java).assert()
            .contains("Jackson writes $valued as the value of its member $valued.card")
        // A Java class, its member's type named by its JVM type, no Kotlin property typing it.
        refusal(VsJavaValuedProperty::class.java).assert().contains(
            "Jackson writes ${JavaCardValue::class.java.name} as the value of its member ${JavaCardValue::class.java.name}" +
                ".card(), a ${ExtraCard::class.java.name}, not as an object",
        )
        // An interface held as itself, which the check of a class written as no object does not ask, whatever it returns.
        listOf(
            VsValuedModelProperty::class.java to VsValuedModel::class.java,
            VsTextModelProperty::class.java to VsTextModel::class.java,
        ).forEach { (state, model) ->
            refusal(state).assert().contains("Jackson writes ${model.name} as the value of its member ${model.name}.")
        }
    }

    @Test
    fun `a generic value class held as a property of a class of the application stops the generation`() {
        val box = VsBox::class.java.name
        refusal(VsBoxProperty::class.java).assert().isEqualTo(
            "Wow's JSON writes ${VsBoxProperty::class.java.name}#v, a $box<${ExtraCard::class.java.name}>, as the value " +
                "of $box.value, of its type argument ${ExtraCard::class.java.name}, which the JVM holds as " +
                "java.lang.Object here, so its schema would be any value, below which no read masks a sensitive value " +
                "the argument holds: declare it in wow { schemaOverrides.put(\"${VsBoxProperty::class.java.name}#v\", " +
                "\"<JSON Schema>\") } or declare it in wow { schemaOverrides.put(\"$box\", \"<JSON Schema>\") }, or " +
                "hold ${ExtraCard::class.java.name} itself.",
        )
        // Through a value class, and with a type parameter of the class that holds it, which may be one.
        refusal(VsBoxedProperty::class.java).assert().contains("${VsBoxedProperty::class.java.name}#v", "$box.value")
        refusal(VsBoxPageProperty::class.java).assert().contains("${VsBoxPage::class.java.name}#box", "$box.value")
        refusal(VsBoxListProperty::class.java).assert()
            .contains("${VsBoxListProperty::class.java.name}#v", "of its type argument kotlin.collections.List<")
    }

    @Test
    fun `a generic value class of platform classes alone is any value, and a declared one stands as a property`() {
        @Suppress("UNCHECKED_CAST")
        val platform = complete(VsBoxPlatformProperty::class.java, Payload.STATE, emptyMap())
            .defs[VsBoxPlatformProperty::class.java.name] as Map<String, Map<String, Any?>>
        val properties = platform["properties"] as Map<*, *>
        listOf("texts", "any", "kinds", "kind").map { properties[it] }.assert().containsOnly(emptyMap<String, Any?>())
        val declared = mapOf(VsBox::class.java.name to CARD_SCHEMA)

        @Suppress("UNCHECKED_CAST")
        val boxed = complete(VsBoxProperty::class.java, Payload.STATE, declared)
            .defs[VsBoxProperty::class.java.name] as Map<String, Map<String, Any?>>
        ((boxed["properties"] as Map<*, *>)["v"] as Map<*, *>)["properties"].assert().isNotNull()
    }

    private fun refusal(type: Class<*>): String =
        assertThrows<IllegalStateException> { complete(type, Payload.STATE, emptyMap()) }.message.orEmpty()

    /**
     * Whether the generation stops on [shape] at [position]: an any-getter's sensitive values always; a declared
     * schema never; else wherever the JVM does not hold a property of it as its member's type.
     */
    private fun stops(shape: Shape, position: Position): Boolean = when {
        position == Position.ANY_GETTER -> true
        shape.declared.isNotEmpty() -> false
        else -> !(shape.unboxed && position.unboxes)
    }

    private fun check(shape: Shape, position: Position) {
        val type = Class.forName("${shape.type.name}${position.suffix}", false, javaClass.classLoader)
        val outcome = try {
            complete(type, position.payload, shape.declared)
        } catch (stopped: IllegalStateException) {
            stopped.message.orEmpty()
        }
        if (stops(shape, position)) {
            // Generated where it should stop: what is written against what that schema says, for the failure.
            val found = (outcome as? Manifest)?.let { problemsOf(it, type, position, shape) }
            val stopped = (outcome as? String).assert().describedAs("generated, not stopped: $found").isNotNull()
            if (position == Position.ANY_GETTER) {
                stopped.contains("${type.name}'s any-getter extras")
            } else {
                stopped.contains(shape.type.name, "schemaOverrides.put(")
            }
            return
        }
        val manifest = outcome as? Manifest ?: throw AssertionError("stopped: $outcome")
        problemsOf(manifest, type, position, shape).assert().isEmpty()
    }

    /** What the sample of [shape] at [position], written by Wow's JSON, meets against [manifest]'s schema of [type]. */
    private fun problemsOf(manifest: Manifest, type: Class<*>, position: Position, shape: Shape): List<String> {
        val written = StateJson.mapper.valueToTree<JsonNode>(sampleOf(type, position, shape.sample()))
        val walk = WrittenWalk(manifest, SENSITIVE)
        @Suppress("UNCHECKED_CAST")
        walk.walk(written, manifest.defs[type.name] as Map<String, Any?>, "", marked = false)
        return walk.problems
    }

    /** An instance of [type], the fixture of [position], holding [value] as the position holds it. */
    private fun sampleOf(type: Class<*>, position: Position, value: Any): Any {
        val constructor = type.kotlin.primaryConstructor!!
        val held: Any = when (position.suffix) {
            "Computed", "Extras" -> return constructor.call("s")
            "List" -> listOf(value)
            "Set" -> setOf(value)
            "Array" -> java.lang.reflect.Array.newInstance(value.javaClass, 1)
                .also { java.lang.reflect.Array.set(it, 0, value) }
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
        /** A card's schema, as a module declares it for a value class over a card: what Wow's JSON writes, marked. */
        const val CARD_SCHEMA = """{"type":"object","properties":{"holder":{"type":"string"},""" +
            """"number":{"type":"string","x-wow-sensitive":{"level":"confidential"}}},"required":["holder","number"]}"""
    }
}
