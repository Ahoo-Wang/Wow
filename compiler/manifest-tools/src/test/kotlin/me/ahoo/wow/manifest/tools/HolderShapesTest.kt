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
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import tools.jackson.databind.JsonNode
import java.util.Optional
import java.util.UUID
import kotlin.reflect.KClass
import kotlin.reflect.full.primaryConstructor

/**
 * What Wow's JSON writes against what the schema marks, for a value held as a type that does not say what is written
 * (#7833): an interface, an abstract class or a sealed type with no type id, which Jackson writes as the class of the
 * value held, and a map keyed by a class, whose key Jackson writes by its toString. At each position the generation
 * stops, naming the class and what to declare, or every path at which a `@Sensitive` value is written carries
 * `x-wow-sensitive`, every key and kind written is one the schema describes, and no key written holds it
 * ([WrittenWalk]). A type of a type id and an open class held as itself are described as before; a schema the module
 * declares for the class stands, though not for a key, which Jackson writes by its toString whatever a schema says.
 */
class HolderShapesTest {
    /** How a shape is used: a state's property, an event's or a command's. */
    private enum class Payload { STATE, EVENT, COMMAND }

    /**
     * A declared type: its class, a value it holds, whether the generation stops on it held as a value ([stops]), the
     * schemas the module declares.
     */
    private class Shape(
        val name: String,
        val type: Class<*>,
        val sample: () -> Any,
        val stops: Boolean,
        val declared: Map<String, String> = emptyMap(),
    )

    /** Where a declared type is held: the suffix of the fixture's class (`<Type><suffix>`), and its payload. */
    private enum class Position(val label: String, val suffix: String, val payload: Payload = Payload.STATE) {
        PROPERTY("a property", "Property"),
        NULLABLE("a nullable property", "Nullable"),
        COMPUTED("a computed property", "Computed"),
        LIST("a list's element", "List"),
        SET("a set's element", "Set"),
        ARRAY("an array's element", "Array"),
        MAP_VALUE("a map's value", "MapValue"),
        MAP_KEY("a map's key", "MapKey"),
        NULLABLE_ELEMENT("a list's nullable element", "NullableElement"),
        TYPE_ARGUMENT("a type argument, Page<X>", "TypeArgument"),
        REFERENCE("an Optional's referent", "Reference"),
        EVENT_PROPERTY("an event's property", "Property", Payload.EVENT),
        EVENT_LIST("an event's list", "List", Payload.EVENT),
        COMMAND_PROPERTY("a command's property", "Property", Payload.COMMAND),
        COMMAND_LIST("a command's list", "List", Payload.COMMAND),
        ANY_GETTER("an any-getter's value", "Extras"),
    }

    private val shapes = listOf(
        Shape(
            "an interface held as a sensitive value type over a string",
            HsCode::class.java,
            { HsSecret(SENSITIVE) },
            true
        ),
        Shape(
            "an interface held as a class of more properties",
            HsCardish::class.java,
            { HsCard("h", SENSITIVE) },
            true
        ),
        Shape("an abstract class", HsBase::class.java, { HsBaseCard("h", SENSITIVE) }, stops = true),
        Shape("a sealed type with no type id", HsSealed::class.java, { HsSealed.Card("h", SENSITIVE) }, stops = true),
        Shape("an interface written @JsonSerialize(as)", HsAs::class.java, { HsAsCard("h", SENSITIVE) }, stops = true),
        Shape(
            "an interface read @JsonDeserialize(as)",
            HsRead::class.java,
            { HsReadCard("h", SENSITIVE) },
            stops = true
        ),
        Shape("a type id of use NONE", HsUntyped::class.java, { HsUntypedCard("h", SENSITIVE) }, stops = true),
        // What the rule does not stop: a declared schema with a reader, a type id that names the classes held, an open class.
        Shape(
            "an interface with a reader, its schema declared",
            HsRead::class.java,
            { HsReadCard("h", SENSITIVE) },
            stops = false,
            declared = mapOf(HsRead::class.java.name to CARD_SCHEMA),
        ),
        Shape(
            "an interface of a type id and its subtypes",
            HsTyped::class.java,
            { HsTypedCard("h", SENSITIVE) },
            false
        ),
        Shape("a sealed type of a type id", HsSealedTyped::class.java, { HsSealedTyped.Card("h", SENSITIVE) }, false),
        Shape("an open class held as itself", HsOpenCard::class.java, { HsOpenCard("h", SENSITIVE) }, stops = false),
    )

    @TestFactory
    fun `each declared type at each position stops the generation, or every sensitive value written is marked`() =
        shapes.flatMap { shape ->
            Position.entries.map { position ->
                DynamicTest.dynamicTest("${shape.name}, as ${position.label}") { check(shape, position) }
            }
        }

    /** A class a map is keyed by: its class, a key of it, and whether the generation stops on a map so keyed. */
    private class Key(val name: String, val fixture: String, val type: Class<*>, val sample: Any, val stops: Boolean)

    /** Where a map is: the suffix of the fixture's class (`Hk<Key><suffix>`), and its payload. */
    private enum class KeyPosition(val label: String, val suffix: String, val payload: Payload = Payload.STATE) {
        PROPERTY("a property's map", "Property"),
        NULLABLE("a nullable property's map", "Nullable"),
        LIST("a list's map", "List"),
        MAP_VALUE("a map's map", "MapValue"),
        TYPE_ARGUMENT("a type argument's map, Page<Map<K, String>>", "TypeArgument"),
        EVENT_PROPERTY("an event's map", "Property", Payload.EVENT),
        COMMAND_PROPERTY("a command's map", "Property", Payload.COMMAND),
        ANY_GETTER("an any-getter's own map", "Extras"),
    }

    private val keys = listOf(
        Key("a class", "Card", HsCard::class.java, HsCard("h", SENSITIVE), stops = true),
        Key(
            "a value class over a class",
            "CardHolder",
            HkCardHolder::class.java,
            HkCardHolder(HsCard("h", SENSITIVE)),
            true
        ),
        Key("any value", "Any", Any::class.java, HsCard("h", SENSITIVE), stops = true),
        Key("a string", "Text", String::class.java, "k", stops = false),
        Key("an enumeration", "Kind", HkKind::class.java, HkKind.ONE, stops = false),
        Key("a value class over a string", "Id", HkId::class.java, HkId("k"), stops = false),
        Key("a @JsonValue string", "Named", HkNamed::class.java, HkNamed("k"), stops = false),
        Key("a UUID", "Uuid", UUID::class.java, UUID(1, 2), stops = false),
        Key("a class of a @JsonKey member", "Keyed", HkKeyed::class.java, HkKeyed("h", SENSITIVE), stops = false),
        Key("a class of a key serializer", "Serialized", HkSerialized::class.java, HkSerialized("h", SENSITIVE), false),
        // A key the author names that is sensitive is refused as a sensitive value type keying a map is.
        Key(
            "a class of a @Sensitive @JsonKey member",
            "SensitiveKeyed",
            HkSensitiveKeyed::class.java,
            HkSensitiveKeyed("h", SENSITIVE),
            true
        ),
        Key(
            "a class of a @JsonKey member of a sensitive value type",
            "SecretKeyed",
            HkSecretKeyed::class.java,
            HkSecretKeyed("h", HsSecret(SENSITIVE)),
            stops = true,
        ),
    )

    @TestFactory
    fun `each key at each position stops the generation, or no key written holds a sensitive value`() =
        keys.flatMap { key ->
            KeyPosition.entries.map { position ->
                DynamicTest.dynamicTest("keyed by ${key.name}, ${position.label}") { checkKey(key, position) }
            }
        }

    @Test
    fun `a held type stops the generation naming it, and a map keyed by a class naming the property and the key`() {
        val cardish = HsCardish::class.java.name
        refusal(HsCardishList::class.java).assert().isEqualTo(
            "Wow's JSON writes a value held as $cardish, an interface with no type id, as the class of the value, by " +
                "that class's own properties, which HsCardish's do not say, so its schema would not be what is " +
                "written: either declare it in wow { schemaOverrides.put(\"$cardish\", \"<JSON Schema>\") } (the " +
                "schema of every class it holds, each @Sensitive value marked (x-wow-sensitive)) and give it a " +
                "reader, give it a type id (@JsonTypeInfo) and the classes it holds (@JsonSubTypes, or a sealed " +
                "type's subclasses), or hold a concrete class.",
        )
        refusal(HsBaseProperty::class.java).assert().contains("${HsBase::class.java.name}, an abstract class with no")
        refusal(HsSealedProperty::class.java).assert().contains("${HsSealed::class.java.name}, a sealed type with no")
        refusal(HsJavaSealedProperty::class.java).assert()
            .contains("${JavaSealedHeld::class.java.name}, a sealed type with no")
        refusal(HsJavaHeldProperty::class.java).assert().contains("${JavaHeld::class.java.name}, an interface with no")
        // Wow's own, but for the query protocol's, which an event or a state may not hold (StoredQueryTypes).
        refusal(HsIdsProperty::class.java).assert().contains("me.ahoo.wow.api.id.Ids, an interface with no type id")
        // A platform key: no @JsonKey member to give it.
        refusal(HkPairProperty::class.java).assert().contains("keys a map by kotlin.Pair", "key serializer")
            .doesNotContain("@JsonKey")
        val card = HsCard::class.java.name
        refusal(HkCardProperty::class.java).assert().isEqualTo(
            "${HkCardProperty::class.java.name}.v keys a map by $card, which Wow's JSON writes as a key by its " +
                "toString, having no key serializer of HsCard, so a key may hold any of its values, which no schema " +
                "describes and no mask reaches: key the map by a String, a number, an enumeration or a value type " +
                "written as one, give HsCard a @JsonKey member or the property or the any-getter a key serializer (" +
                "@JsonSerialize(keyUsing = …)), or hold the entries as a list of objects, the key a property.",
        )
    }

    @Test
    fun `a property's declared schema stands, a property's key serializer is the author's word, the platform's types stay`() {
        val declared = mapOf("${HsReadProperty::class.java.name}#v" to CARD_SCHEMA)
        described(
            outcomeOf(HsReadProperty::class.java, Payload.STATE, declared),
            HsReadProperty("s", HsReadCard("h", SENSITIVE))
        )
        // Without a reader, even a declared property schema stops on a state (#10389).
        refusal(HsCardishProperty::class.java, mapOf("${HsCardishProperty::class.java.name}#v" to CARD_SCHEMA))
            .assert().contains("has no reader for", HsCardish::class.java.name)
        described(
            outcomeOf(HkUsingProperty::class.java, Payload.STATE, emptyMap()),
            HkUsingProperty("s", mapOf(HsCard("h", SENSITIVE) to "x")),
        )
        // A @JsonKey member sensitive through an annotation class is refused; a Java class's, on a field or a method,
        // is the author's word.
        refusal(HkPersonalKeyedProperty::class.java).assert()
            .contains("whose @JsonKey member ${HkPersonalKeyed::class.java.name}.number is sensitive")
        described(
            outcomeOf(HkJavaFieldProperty::class.java, Payload.STATE, emptyMap()),
            HkJavaFieldProperty("s", mapOf(JavaKeys.OnField("h", SENSITIVE) to "x")),
        )
        described(
            outcomeOf(HkJavaMethodProperty::class.java, Payload.STATE, emptyMap()),
            HkJavaMethodProperty("s", mapOf(JavaKeys.OnMethod("h", SENSITIVE) to "x")),
        )
        // On an any-getter and on a constructor's parameter too, where Jackson reads it.
        described(outcomeOf(HkUsingExtras::class.java, Payload.STATE, emptyMap()), HkUsingExtras("s"))
        described(
            outcomeOf(HkParamUsingProperty::class.java, Payload.STATE, emptyMap()),
            HkParamUsingProperty("s", mapOf(HsCard("h", SENSITIVE) to "x")),
        )
        // A key is no name a declared schema changes: the property's declaration lifts no key's stop.
        refusal(HkCardProperty::class.java, mapOf("${HkCardProperty::class.java.name}#v" to "{}")).assert()
            .contains("keys a map by ${HsCard::class.java.name}")
        // A value class over a number is written as the number; a @JsonSerialize that names no key serializer and a
        // disabled @JsonKey say no key text.
        described(
            outcomeOf(HkCountProperty::class.java, Payload.STATE, emptyMap()),
            HkCountProperty("s", mapOf(HkCount(3) to "x")),
        )
        refusal(HkTypedProperty::class.java).assert().contains("keys a map by ${HkTyped::class.java.name}")
        refusal(HkUnkeyedProperty::class.java).assert().contains("keys a map by ${HkUnkeyed::class.java.name}")
        complete(HsPlatformProperty::class.java, Payload.STATE, emptyMap()).defs.assert()
            .containsKey("shop.plan")
    }

    /** The message the generation of [type], with the schemas [declared], stops with. */
    private fun refusal(type: Class<*>, declared: Map<String, String> = emptyMap()): String =
        outcomeOf(type, Payload.STATE, declared) as? String ?: throw AssertionError("generated, not stopped")

    private fun check(shape: Shape, position: Position) {
        val type = Class.forName("${shape.type.name}${position.suffix}", false, javaClass.classLoader)
        val outcome = outcomeOf(type, position.payload, shape.declared)
        val stops = position == Position.MAP_KEY || position == Position.ANY_GETTER || shape.stops
        val sample = { sampleOf(type, position, shape.sample()) }
        if (!stops) return described(outcome, sample())
        val stopped = stopped(outcome, sample)
        when (position) {
            Position.MAP_KEY -> stopped.contains("keys a map by ${shape.type.name}")
            Position.ANY_GETTER -> stopped.contains("${type.name}'s any-getter extras")
            else -> stopped.contains(shape.type.name, "schemaOverrides.put(")
        }
    }

    private fun checkKey(key: Key, position: KeyPosition) {
        val type = Class.forName("${HkKind::class.java.packageName}.Hk${key.fixture}${position.suffix}")
        val outcome = outcomeOf(type, position.payload, emptyMap())
        val map = mapOf(key.sample to "x")
        val sample = {
            val constructor = type.kotlin.primaryConstructor!!
            when (position) {
                KeyPosition.ANY_GETTER -> constructor.call("s")
                KeyPosition.LIST -> constructor.call("s", listOf(map))
                KeyPosition.MAP_VALUE -> constructor.call("s", mapOf("a" to map))
                KeyPosition.TYPE_ARGUMENT -> constructor.call("s", Page(map, listOf(map), mapOf("a" to map)))
                else -> constructor.call("s", map)
            }
        }
        if (!key.stops) return described(outcome, sample())
        val stopped = stopped(outcome, sample)
        if (position == KeyPosition.ANY_GETTER) {
            stopped.contains("${type.name}'s any-getter extras", "keyed by ${key.type.name}")
        } else {
            stopped.contains("keys a map by ${key.type.name}")
        }
    }

    /** The stop [outcome] is, or a failure naming what [sample] meets against the schema generated in its place. */
    private fun stopped(outcome: Any, sample: () -> Any) =
        (outcome as? String).assert()
            .describedAs("generated, not stopped: ${(outcome as? Manifest)?.let { problemsOf(it, sample()) }}")
            .isNotNull()

    /** That [outcome] is a Manifest, against whose schema [sample] meets nothing. */
    private fun described(outcome: Any, sample: Any) {
        val manifest = outcome as? Manifest ?: throw AssertionError("stopped: $outcome")
        problemsOf(manifest, sample).assert().isEmpty()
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
                // The array's own component class, which the value held is not.
                val element = constructor.parameters[1].type.arguments.single().type!!.classifier as KClass<*>
                java.lang.reflect.Array.newInstance(element.java, 1).also { java.lang.reflect.Array.set(it, 0, value) }
            }
            "MapValue" -> mapOf("a" to value)
            "MapKey" -> mapOf(value to "x")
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
        /** A card's schema, as a module declares it for a type that holds a card: what Wow's JSON writes, marked. */
        const val CARD_SCHEMA = """{"type":"object","properties":{"holder":{"type":"string"},""" +
            """"number":{"type":"string","x-wow-sensitive":{"level":"confidential"}}},"required":["holder","number"]}"""
    }
}
