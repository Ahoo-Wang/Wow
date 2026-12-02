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

import com.fasterxml.jackson.annotation.JsonTypeInfo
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
import org.junit.jupiter.api.TestFactory
import tools.jackson.databind.JsonNode
import java.util.Optional
import java.util.OptionalDouble
import java.util.OptionalInt
import java.util.OptionalLong
import java.util.concurrent.atomic.AtomicReference

/** A reference whose one type parameter is its referent. */
open class Ref<T>(value: T?) : AtomicReference<T>(value)

/** A reference that fixes its referent, a scalar. */
class TextRef(value: String?) : AtomicReference<String>(value)

/** A reference that fixes its referent, a card. */
class CardRef(value: ExtraCard?) : AtomicReference<ExtraCard>(value)

/** A reference that fixes its referent, a list of cards. */
class CardsRef(value: List<ExtraCard>?) : AtomicReference<List<ExtraCard>>(value)

/** A reference that fixes its referent, a map of cards. */
class CardMapRef(value: Map<String, ExtraCard>?) : AtomicReference<Map<String, ExtraCard>>(value)

/** A reference whose type parameter is the element of its referent, a list. */
class ListOf<T>(value: List<T>?) : AtomicReference<List<T>>(value)

/** A reference with a type parameter of its own that is not its referent, a card. */
class CardTagged<L>(value: ExtraCard?) : AtomicReference<ExtraCard>(value)

/** A reference with a type parameter of its own that is not its referent, a sensitive value type. */
class IbanTagged<L>(value: ExtraIban?) : AtomicReference<ExtraIban>(value)

/** A reference of two type parameters, the second its referent. */
class Both<A, B>(value: B?) : AtomicReference<B>(value)

/** A class of one generic property, whose argument may be null. */
data class NBox<T>(val value: T)

/** An enumeration, a referent of no sensitive value. */
enum class ExtraKind { PLAIN, RICH }

/** A sealed type of a type id, one subtype of which holds a card. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
sealed interface ExtraMedium {
    /** A medium of paper: nothing sensitive. */
    data class Paper(val pages: Int) : ExtraMedium

    /** A medium of a card. */
    data class Wired(val card: ExtraCard) : ExtraMedium
}

/** A class of one type parameter, held as a value, in a list and as a map's values. */
class Page<T>(val item: T, val items: List<T>, val byKey: Map<String, T>)

/** A map of optionals, a class of its own. */
class CardOptionals : HashMap<String, Optional<ExtraCard>>()

/** A list of references, a class of its own. */
class CardRefList : ArrayList<AtomicReference<ExtraCard>>()

class RsArrayNullable(val sku: String, val cards: AtomicReference<Array<ExtraCard?>>)
class RsArrayOfArrays(val sku: String, val cards: AtomicReference<Array<Array<ExtraCard>?>>)
class RsRefArray(val sku: String, val cards: Array<AtomicReference<ExtraCard>>)
class RsNestedLists(val sku: String, val cards: List<List<Optional<ExtraCard>>>)
class RsMapOfLists(val sku: String, val cards: Map<String, List<AtomicReference<ExtraCard>>>)
class RsSequence(val sku: String, val cards: Sequence<Optional<ExtraCard>>)
class RsIterable(val sku: String, val cards: Iterable<AtomicReference<ExtraCard>>)
class RsSet(val sku: String, val cards: Set<Optional<ExtraCard>>)
class RsMapClass(val sku: String, val cards: CardOptionals)
class RsListClass(val sku: String, val cards: CardRefList)
class RsPage(val sku: String, val page: Page<AtomicReference<ExtraCard>>)
class RsPair(val sku: String, val pair: Pair<AtomicReference<ExtraCard>, String>)
class RsTriple(val sku: String, val triple: Triple<Optional<ExtraCard>, String, Int>)

/** A state whose computed property is a reference of a card. */
class RsComputedCard(val sku: String) {
    val card: AtomicReference<ExtraCard> get() = AtomicReference(ExtraCard("h", "N-1"))
}

class RsEnumRef(val sku: String, val kind: AtomicReference<ExtraKind>)
class RsSealedRef(val sku: String, val medium: Optional<ExtraMedium>)
class RsOut(val sku: String, val card: AtomicReference<out ExtraCard>)

class RsAtomic(val sku: String, val card: AtomicReference<ExtraCard>)
class RsOptional(val sku: String, val card: Optional<ExtraCard>)
class RsTextRef(val sku: String, val text: TextRef)
class RsPrimitives(val sku: String, val count: OptionalInt, val total: OptionalLong, val rate: OptionalDouble)
class RsRef(val sku: String, val card: Ref<ExtraCard>)
class RsList(val sku: String, val cards: AtomicReference<List<ExtraCard>>)
class RsMap(val sku: String, val cards: AtomicReference<Map<String, ExtraCard>>)
class RsArray(val sku: String, val cards: AtomicReference<Array<ExtraCard>>)
class RsNullable(val sku: String, val card: AtomicReference<ExtraCard?>)
class RsInList(val sku: String, val cards: List<AtomicReference<ExtraCard>>)
class RsAsValue(val sku: String, val cards: Map<String, Optional<ExtraCard>>)
class RsNullableBox(val sku: String, val box: Optional<NBox<String?>>)
class RsNullableItems(val sku: String, val cards: AtomicReference<List<ExtraCard?>>)
class RsNullableRefInList(val sku: String, val cards: List<AtomicReference<ExtraCard>?>)
class RsNullableOptionalAsValue(val sku: String, val cards: Map<String, Optional<ExtraCard>?>)

class RsOptionalListsAsValue(val sku: String, val cards: Map<String, List<Optional<ExtraCard>?>>)

/** An event that is itself a reference: the generator meets it as a type on its own, the payload's root. */
class RefEvent<T>(value: T?) : AtomicReference<T>(value)
class RsCardRef(val sku: String, val card: CardRef)
class RsCardsRef(val sku: String, val cards: CardsRef)
class RsCardMapRef(val sku: String, val cards: CardMapRef)
class RsListOf(val sku: String, val cards: ListOf<ExtraCard>)
class RsTagged(val sku: String, val card: CardTagged<String>)
class RsIbanTagged(val sku: String, val iban: IbanTagged<String>)
class RsBoth(val sku: String, val card: Both<String, ExtraCard>)
class RsRefOfRef(val sku: String, val card: AtomicReference<AtomicReference<ExtraCard>>)
class RsRefOfRefInList(val sku: String, val cards: List<Optional<Optional<ExtraCard>>>)
class RsRefOfRefAsValue(val sku: String, val cards: Map<String, AtomicReference<AtomicReference<ExtraCard>>>)

/**
 * What Wow's JSON writes against what the schema marks, for each shape a reference type is declared in (#7771): the
 * generation stops, or every path at which a `@Sensitive` value is written carries `x-wow-sensitive` in the generated
 * schema (through `$ref`, properties, items, map values and alternatives), and every key and kind written is one the
 * schema describes. A reference is described as its referent only where its one type argument is its referent and no
 * reference itself, or where it has none and refers to a scalar; any other stops the build ([ReferenceTypes]).
 */
class ReferenceShapesTest {
    /** How a shape is used: a state's property, an event's or a command's. */
    private enum class Payload { STATE, EVENT, COMMAND }

    /** One shape: the class, an instance as it is stored, and whether the generation stops on it. */
    private class Shape(val type: Class<*>, val sample: Any, val stops: Boolean, val payload: Payload = Payload.STATE)

    private val card = ExtraCard("h", NUMBER)

    private val shapes: Map<String, Shape> = mapOf(
        "AtomicReference<Card>" to Shape(RsAtomic::class.java, RsAtomic("s", AtomicReference(card)), stops = false),
        "AtomicReference<Card>, empty" to Shape(RsAtomic::class.java, RsAtomic("s", AtomicReference(null)), stops = false),
        "Optional<Card>" to Shape(RsOptional::class.java, RsOptional("s", Optional.of(card)), stops = false),
        "Optional<Card>, empty" to Shape(RsOptional::class.java, RsOptional("s", Optional.empty()), stops = false),
        "OptionalInt, OptionalLong, OptionalDouble" to Shape(
            RsPrimitives::class.java,
            RsPrimitives("s", OptionalInt.of(1), OptionalLong.empty(), OptionalDouble.of(0.5)),
            stops = false,
        ),
        "TextRef : AtomicReference<String>, described as the string" to
            Shape(RsTextRef::class.java, RsTextRef("s", TextRef("t")), stops = false),
        "Ref<T> : AtomicReference<T> as Ref<Card>" to Shape(RsRef::class.java, RsRef("s", Ref(card)), stops = false),
        "AtomicReference<List<Card>>" to Shape(RsList::class.java, RsList("s", AtomicReference(listOf(card))), stops = false),
        "AtomicReference<Map<String, Card>>" to
            Shape(RsMap::class.java, RsMap("s", AtomicReference(mapOf("a" to card))), stops = false),
        "AtomicReference<Array<Card>>" to
            Shape(RsArray::class.java, RsArray("s", AtomicReference(arrayOf(card))), stops = false),
        "AtomicReference<Card?>" to Shape(RsNullable::class.java, RsNullable("s", AtomicReference(card)), stops = false),
        "List<AtomicReference<Card>>" to
            Shape(RsInList::class.java, RsInList("s", listOf(AtomicReference(card), AtomicReference(null))), stops = false),
        "Map<String, Optional<Card>>" to Shape(
            RsAsValue::class.java,
            RsAsValue("s", mapOf("a" to Optional.of(card), "b" to Optional.empty())),
            stops = false,
        ),
        "Optional<NBox<String?>>" to
            Shape(RsNullableBox::class.java, RsNullableBox("s", Optional.of(NBox(null))), stops = false),
        "AtomicReference<List<Card?>>" to Shape(
            RsNullableItems::class.java,
            RsNullableItems("s", AtomicReference(listOf(card, null))),
            stops = false,
        ),
        "Java AtomicReference<? extends Card>" to
            Shape(JavaWildcardRefState::class.java, JavaWildcardRefState("s", JavaSecretCard.of(NUMBER)), stops = false),
        "AtomicReference<Card> in an event" to
            Shape(RsAtomic::class.java, RsAtomic("s", AtomicReference(card)), stops = false, payload = Payload.EVENT),
        "Optional<Card> in a command" to
            Shape(RsOptional::class.java, RsOptional("s", Optional.of(card)), stops = false, payload = Payload.COMMAND),
        "List<AtomicReference<Card>?>, described as the card taking null" to Shape(
            RsNullableRefInList::class.java,
            RsNullableRefInList("s", listOf(AtomicReference(card), AtomicReference(null), null)),
            stops = false,
        ),
        "List<AtomicReference<Card>?> in an event" to Shape(
            RsNullableRefInList::class.java,
            RsNullableRefInList("s", listOf(AtomicReference(card), null)),
            stops = false,
            payload = Payload.EVENT,
        ),
        "List<AtomicReference<Card>?> in a command" to Shape(
            RsNullableRefInList::class.java,
            RsNullableRefInList("s", listOf(AtomicReference(card), null)),
            stops = false,
            payload = Payload.COMMAND,
        ),
        "Map<String, Optional<Card>?>, described as the card taking null" to Shape(
            RsNullableOptionalAsValue::class.java,
            RsNullableOptionalAsValue("s", mapOf("a" to Optional.of(card), "b" to Optional.empty(), "c" to null)),
            stops = false,
        ),
        "Map<String, Optional<Card>?> in an event" to Shape(
            RsNullableOptionalAsValue::class.java,
            RsNullableOptionalAsValue("s", mapOf("a" to Optional.of(card), "c" to null)),
            stops = false,
            payload = Payload.EVENT,
        ),
        "Map<String, Optional<Card>?> in a command" to Shape(
            RsNullableOptionalAsValue::class.java,
            RsNullableOptionalAsValue("s", mapOf("a" to Optional.of(card), "c" to null)),
            stops = false,
            payload = Payload.COMMAND,
        ),
        "Map<String, List<Optional<Card>?>>, described as cards taking null" to Shape(
            RsOptionalListsAsValue::class.java,
            RsOptionalListsAsValue("s", mapOf("a" to listOf(Optional.of(card), Optional.empty(), null))),
            stops = false,
        ),
        "an event that is a reference, met as a type on its own" to
            Shape(RefEvent::class.java, RefEvent(card), stops = true, payload = Payload.EVENT),
        "AtomicReference<Array<Card?>>, the elements taking null" to Shape(
            RsArrayNullable::class.java,
            RsArrayNullable("s", AtomicReference(arrayOf(card, null))),
            stops = false,
        ),
        "AtomicReference<Array<Array<Card>?>>, the inner arrays taking null" to Shape(
            RsArrayOfArrays::class.java,
            RsArrayOfArrays("s", AtomicReference(arrayOf(arrayOf(card), null))),
            stops = false,
        ),
        "Array<AtomicReference<Card>>" to Shape(
            RsRefArray::class.java,
            RsRefArray("s", arrayOf(AtomicReference(card), AtomicReference(null))),
            stops = false,
        ),
        "List<List<Optional<Card>>>" to
            Shape(RsNestedLists::class.java, RsNestedLists("s", listOf(listOf(Optional.of(card)))), stops = false),
        "Map<String, List<AtomicReference<Card>>>" to Shape(
            RsMapOfLists::class.java,
            RsMapOfLists("s", mapOf("a" to listOf(AtomicReference(card)))),
            stops = false,
        ),
        "Sequence<Optional<Card>>" to
            Shape(RsSequence::class.java, RsSequence("s", sequenceOf(Optional.of(card))), stops = false),
        "Iterable<AtomicReference<Card>>" to
            Shape(RsIterable::class.java, RsIterable("s", listOf(AtomicReference(card))), stops = false),
        "Set<Optional<Card>>" to Shape(RsSet::class.java, RsSet("s", setOf(Optional.of(card))), stops = false),
        "a map class of Optional<Card>" to Shape(
            RsMapClass::class.java,
            RsMapClass("s", CardOptionals().apply { put("a", Optional.of(card)) }),
            stops = false,
        ),
        "a list class of AtomicReference<Card>" to Shape(
            RsListClass::class.java,
            RsListClass("s", CardRefList().apply { add(AtomicReference(card)) }),
            stops = false,
        ),
        "Page<AtomicReference<Card>>: item, items, byKey" to Shape(
            RsPage::class.java,
            RsPage("s", Page(AtomicReference(card), listOf(AtomicReference(card)), mapOf("a" to AtomicReference(card)))),
            stops = false,
        ),
        "Pair<AtomicReference<Card>, String>" to
            Shape(RsPair::class.java, RsPair("s", AtomicReference(card) to "t"), stops = false),
        "Triple<Optional<Card>, String, Int>" to
            Shape(RsTriple::class.java, RsTriple("s", Triple(Optional.of(card), "t", 1)), stops = false),
        "a computed AtomicReference<Card>" to Shape(RsComputedCard::class.java, RsComputedCard("s"), stops = false),
        "Java field and getter AtomicReference<Card>" to
            Shape(JavaRefState::class.java, JavaRefState("s", JavaSecretCard.of(NUMBER)), stops = false),
        "AtomicReference<an enumeration>" to
            Shape(RsEnumRef::class.java, RsEnumRef("s", AtomicReference(ExtraKind.RICH)), stops = false),
        "Optional<a sealed type>, its subtype holding a card" to
            Shape(RsSealedRef::class.java, RsSealedRef("s", Optional.of(ExtraMedium.Wired(card))), stops = false),
        "AtomicReference<out Card>" to Shape(RsOut::class.java, RsOut("s", AtomicReference(card)), stops = false),
        "CardRef : AtomicReference<Card>" to Shape(RsCardRef::class.java, RsCardRef("s", CardRef(card)), stops = true),
        "CardsRef : AtomicReference<List<Card>>" to
            Shape(RsCardsRef::class.java, RsCardsRef("s", CardsRef(listOf(card))), stops = true),
        "CardMapRef : AtomicReference<Map<String, Card>>" to
            Shape(RsCardMapRef::class.java, RsCardMapRef("s", CardMapRef(mapOf("a" to card))), stops = true),
        "ListOf<T> : AtomicReference<List<T>> as ListOf<Card>" to
            Shape(RsListOf::class.java, RsListOf("s", ListOf(listOf(card))), stops = true),
        "CardTagged<L> : AtomicReference<Card> as CardTagged<String>" to
            Shape(RsTagged::class.java, RsTagged("s", CardTagged(card)), stops = true),
        "IbanTagged<L> : AtomicReference<Iban> as IbanTagged<String>" to
            Shape(RsIbanTagged::class.java, RsIbanTagged("s", IbanTagged(ExtraIban(NUMBER))), stops = true),
        "Both<A, B> : AtomicReference<B> as Both<String, Card>" to
            Shape(RsBoth::class.java, RsBoth("s", Both(card)), stops = true),
        "AtomicReference<AtomicReference<Card>>" to
            Shape(RsRefOfRef::class.java, RsRefOfRef("s", AtomicReference(AtomicReference(card))), stops = true),
        "List<Optional<Optional<Card>>>" to Shape(
            RsRefOfRefInList::class.java,
            RsRefOfRefInList("s", listOf(Optional.of(Optional.of(card)))),
            stops = true,
        ),
        "Map<String, AtomicReference<AtomicReference<Card>>>" to Shape(
            RsRefOfRefAsValue::class.java,
            RsRefOfRefAsValue("s", mapOf("a" to AtomicReference(AtomicReference(card)))),
            stops = true,
        ),
        "CardRef : AtomicReference<Card> in an event" to
            Shape(RsCardRef::class.java, RsCardRef("s", CardRef(card)), stops = true, payload = Payload.EVENT),
        "AtomicReference<AtomicReference<Card>> in a command" to Shape(
            RsRefOfRef::class.java,
            RsRefOfRef("s", AtomicReference(AtomicReference(card))),
            stops = true,
            payload = Payload.COMMAND,
        ),
    )

    @TestFactory
    fun `each reference shape stops the generation, or every sensitive value written is marked`(): List<DynamicTest> =
        shapes.map { (name, shape) -> DynamicTest.dynamicTest(name) { check(shape) } }

    @TestFactory
    fun `a raw reference is any value, as documented`(): List<DynamicTest> = listOf(
        DynamicTest.dynamicTest("Java raw AtomicReference") {
            val manifest = complete(JavaRawRefState::class.java, Payload.STATE)
            val schema = schemaOf(manifest, JavaRawRefState::class.java)
            val property = (schema["properties"] as Map<*, *>)["card"] as Map<*, *>
            (property.keys - setOf("x-wow-class", "description")).filter { it != "type" || property[it] != "null" }
                .assert().isEmpty()
        },
    )

    private fun check(shape: Shape) {
        val outcome = try {
            complete(shape.type, shape.payload)
        } catch (stopped: IllegalStateException) {
            stopped.message.orEmpty()
        }
        if (shape.stops) {
            (outcome as? String).assert().isNotNull().contains(REMEDY)
            return
        }
        val manifest = outcome as? Manifest ?: throw AssertionError("stopped: $outcome")
        val written = StateJson.mapper.valueToTree<JsonNode>(shape.sample)
        val walk = Walk(manifest).also { it.walk(written, schemaOf(manifest, shape.type), "", marked = false) }
        walk.problems.assert().isEmpty()
    }

    private fun complete(type: Class<*>, payload: Payload): Manifest {
        val fragment = when (payload) {
            Payload.STATE -> stateFragment(type)
            Payload.EVENT -> fragmentOf(events = listOf(EventManifest("Noted", schema = schemaRef(type.name))))
            Payload.COMMAND -> fragmentOf(commands = listOf(CommandManifest("Note", schema = schemaRef(type.name))))
        }
        return SchemaIntrospector(javaClass.classLoader).complete(fragment)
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

    @Suppress("UNCHECKED_CAST")
    private fun schemaOf(
        manifest: Manifest,
        type: Class<*>
    ): Map<String, Any?> = manifest.defs[type.name] as Map<String, Any?>

    /**
     * What is written against what [manifest]'s schemas say, at each path: each key written is declared, each kind
     * written is described, and each sensitive value written is marked by an enclosing property; [problems] each.
     */
    @Suppress("UNCHECKED_CAST")
    private class Walk(private val manifest: Manifest) {
        val problems = mutableListOf<String>()

        /** [written] against [schema] at [path], [marked] where an enclosing property carries the mark. */
        fun walk(written: JsonNode, schema: Map<String, Any?>, path: String, marked: Boolean) {
            val mark = marked || QueryKeywords.SENSITIVE_KEYWORD in schema
            if (walkComposite(written, schema, path, mark)) return
            val types = (schema["type"] as? List<*>)?.toSet() ?: setOfNotNull(schema["type"])
            val free = types.isEmpty() && "properties" !in schema && "items" !in schema && "allOf" !in schema
            when {
                free -> if (NUMBER in written.toString()) problems += "$path: a sensitive value under any value"
                written.isNull -> if ("null" !in types) problems += "$path: null, which the schema does not take"
                written.isObject -> walkObject(written, schema, types, path, mark)
                written.isArray -> walkArray(written, schema, types, path, mark)
                else -> walkScalar(written, types, path, mark)
            }
        }

        /**
         * [written] against what [schema] refers to, or against its alternatives, one of which describes it; whether
         * that is all [schema] says. Each member of an `allOf` describes it as well.
         */
        private fun walkComposite(written: JsonNode, schema: Map<String, Any?>, path: String, mark: Boolean): Boolean {
            (schema["\$ref"] as? String)?.let { ref ->
                walk(written, manifest.defs[Manifest.schemaKey(ref)] as Map<String, Any?>, path, mark)
                return true
            }
            (schema["allOf"] as? List<Map<String, Any?>>)?.let { members ->
                walk(written, merged(schema - "allOf", members), path, mark)
                return true
            }
            val branches = (schema["anyOf"] ?: schema["oneOf"]) as? List<Map<String, Any?>> ?: return false
            val taken = branches.any { branch ->
                Walk(manifest).also { it.walk(written, branch, path, mark) }.problems.isEmpty()
            }
            if (!taken) problems += "$path: no alternative describes $written"
            return true
        }

        /** [schema] and the members of its `allOf` as one schema: their properties together, each described once. */
        private fun merged(schema: Map<String, Any?>, members: List<Map<String, Any?>>): Map<String, Any?> {
            val resolved = members.map { member ->
                (member["\$ref"] as? String)?.let { manifest.defs[Manifest.schemaKey(it)] as Map<String, Any?> } ?: member
            }
            val properties = (listOf(schema) + resolved).flatMap {
                (it["properties"] as? Map<String, Any?>).orEmpty().entries
            }.associate { it.key to it.value }
            return (resolved + schema).fold(emptyMap<String, Any?>()) { all, part -> all + part } +
                mapOf("properties" to properties)
        }

        private fun walkObject(written: JsonNode, schema: Map<String, Any?>, types: Set<Any?>, path: String, mark: Boolean) {
            if (types.isNotEmpty() && "object" !in types) problems += "$path: an object, described as $types"
            val properties = schema["properties"] as? Map<String, Map<String, Any?>> ?: emptyMap()
            val additional = schema["additionalProperties"]
            written.properties().forEach { (name, value) ->
                val child = properties[name] ?: (additional as? Map<String, Any?>)
                when {
                    child != null -> walk(value, child, "$path.$name", mark && name !in properties)
                    additional == true -> if (NUMBER in value.toString()) problems += "$path.$name: unmarked"
                    else -> problems += "$path.$name: a key the schema does not declare"
                }
            }
        }

        private fun walkArray(written: JsonNode, schema: Map<String, Any?>, types: Set<Any?>, path: String, mark: Boolean) {
            if ("array" !in types) problems += "$path: an array, described as $types"
            val items = schema["items"] as? Map<String, Any?>
            written.forEachIndexed { index, value ->
                if (items == null) {
                    problems += "$path[$index]: no items"
                } else {
                    walk(value, items, "$path[$index]", mark)
                }
            }
        }

        private fun walkScalar(written: JsonNode, types: Set<Any?>, path: String, mark: Boolean) {
            val kind = when {
                written.isString -> "string"
                written.isIntegralNumber -> "integer"
                written.isNumber -> "number"
                else -> "boolean"
            }
            val described = kind in types || (kind == "integer" && "number" in types)
            if (!described) problems += "$path: a $kind, described as $types"
            if (written.isString && written.asString() == NUMBER && !mark) problems += "$path: a sensitive value unmarked"
        }
    }

    private companion object {
        const val NUMBER = "N-1"

        /** What the stop says to do, in every stop of a reference ([ReferenceTypes]). */
        const val REMEDY = "declare it as Optional<X> or AtomicReference<X>, or hold X?"
    }
}
