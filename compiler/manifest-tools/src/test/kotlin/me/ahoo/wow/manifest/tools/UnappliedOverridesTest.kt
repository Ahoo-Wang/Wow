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

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonFilter
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.commandFragment
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.schema.SchemaOverrideResources
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.ser.std.ToStringSerializer
import java.io.File
import java.net.URLClassLoader
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A schema a module declares (`wow { schemaOverrides }`) that applies to nothing is told of by its key: a property's
 * key that no property of its class has is refused, or, only an api jar's, warned of with the jar; any other unused one
 * of the module's own is warned of; and one a schema was written by is neither.
 */
class UnappliedOverridesTest {
    open class BaseState(val extra: JsonNode)

    class SubState(extra: JsonNode) : BaseState(extra)

    class RenamedState(@JsonProperty("order_no") val number: JsonNode)

    class IgnoringState(val id: String) {
        @get:JsonIgnore
        val secret: JsonNode? = null
    }

    class PlainState(val id: String)

    /** A class no fragment of these tests holds. */
    class Unheld(val note: String)

    /** Two properties written under one name, which Jackson refuses to describe. */
    class Conflicting(@get:JsonProperty("same") val one: String, @get:JsonProperty("same") val other: String)

    interface Titled {
        val title: String
    }

    open class BaseCommand(@field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val secret: JsonNode)

    class SubCommand(secret: JsonNode) : BaseCommand(secret)

    @JsonFilter("unapplied")
    class Filtered(val note: String)

    class FilteredResponse(val item: Filtered)

    class LongText : ValueDeserializer<Long>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Long = p.valueAsString.toLong()
    }

    class SerializedState(
        @field:JsonSerialize(using = ToStringSerializer::class)
        @param:JsonDeserialize(using = LongText::class)
        val no: Long,
    )

    class FormattedState(
        @JsonProperty("opened_at")
        @field:JsonFormat(shape = JsonFormat.Shape.NUMBER)
        val openedAt: Instant,
    )

    @JsonSerialize(using = ToStringSerializer::class)
    class Coded(val code: String)

    class OpenResponse(val id: String) {
        @get:JsonAnyGetter
        val more: Map<String, Coded> = emptyMap()
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    abstract class OpenPay

    class PayState(val pay: OpenPay)

    class PairOfPays(val pay: OpenPay, val other: OpenPay)

    @JvmInline
    value class Wrapping(val held: Filtered)

    class Valued(@get:JsonValue val held: Filtered)

    class WrappingResponse(val wrapped: List<Wrapping>)

    class ValuedResponse(val valued: Valued)

    @JvmInline
    value class CardNumber(val value: String)

    @JvmInline
    value class BillingCard(val number: CardNumber)

    enum class KeyKind { A, B }

    class DirectCardState(val card: CardNumber)

    class NestedCardState(val card: BillingCard)

    class WriteOnlyCardPayload(
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        val card: CardNumber,
        val id: String,
    )

    class NullableCardState(val card: CardNumber?)

    class MapKeyCardState(val cards: Map<CardNumber, Long>)

    class MapKeyEnumState(val byKind: Map<KeyKind, Long>)

    class ListCardState(val cards: List<CardNumber>)

    class UnwrappedPayment(val card: JsonNode, val id: String)

    class UnwrappedOrderState(@field:JsonUnwrapped @param:JsonUnwrapped val payment: UnwrappedPayment)

    class UnwrappedMapState(@field:JsonUnwrapped @param:JsonUnwrapped val notes: Map<String, JsonNode>)

    class SetterUnwrappedState {
        private var payment: UnwrappedPayment? = null

        @JsonUnwrapped
        fun setPayment(value: UnwrappedPayment) {
            payment = value
        }
    }

    class DirectWrappingResponse(val wrapped: Wrapping)

    class PairState(val pair: Pair<JsonNode, String>)

    class MissingDep

    class HolderWithMissingDep(val dep: MissingDep)

    interface Pass

    class RoundPass(val number: String) : Pass

    /** A property that lists the subtypes of its type itself, as which it is written. */
    class ListedPassState(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
        @field:JsonSubTypes(JsonSubTypes.Type(RoundPass::class, name = "round"))
        val pass: Pass,
    )

    @JvmInline
    value class CardNumbers(val all: List<String>) : List<String> by all

    @JvmInline
    value class CardsByOwner(val all: Map<String, String>) : Map<String, String> by all

    class WalletState(val groups: List<CardNumbers>)

    /** Each place a container boxes a value class that is a collection or a map. */
    class BoxedCardsState(
        val listed: List<CardNumbers>,
        val nullable: List<CardNumbers?>,
        val named: Map<String, CardNumbers>,
        val owned: List<CardsByOwner>,
    )

    class UnboxedWalletState(val numbers: CardNumbers)

    class Note(val text: String)

    class Notebook : HashMap<String, Note>()

    class NotesState(val notes: Map<String, Note>)

    class NotebooksState(val books: List<Notebook>)

    private fun key(type: Class<*>, property: String) = "${type.name}#$property"

    @Suppress("UNCHECKED_CAST")
    private fun propertyOf(manifest: Manifest, type: Class<*>, property: String): Map<String, Any?> =
        (defOf(manifest, type)["properties"] as Map<String, Map<String, Any?>>).getValue(property)

    /** The key of the definition of [type], a class of this test's: a collection's or a map's says no `x-wow-class`. */
    private fun keyOf(type: Class<*>): String = "shop.${javaClass.simpleName}.${type.simpleName}"

    private fun requestFragment(type: Class<*>): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                routes = listOf(
                    ServiceRouteManifest(
                        name = "submit",
                        route = RouteManifest("POST", "/submit"),
                        request = Manifest.refSchema(type.name),
                    ),
                ),
            ),
        ),
    )

    private fun responseFragment(type: Class<*>): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                routes = listOf(
                    ServiceRouteManifest(
                        name = "view",
                        route = RouteManifest("GET", "/view"),
                        response = Manifest.refSchema(type.name),
                    ),
                ),
            ),
        ),
    )

    /** What completing [fragment] tells of the declared [overrides], but of a type it has no value of to probe. */
    private fun warningsOf(
        overrides: Map<String, String>,
        fragment: Manifest,
        loader: ClassLoader = javaClass.classLoader,
    ): List<String> {
        val warnings = mutableListOf<String>()
        SchemaIntrospector(loader, overrides, WrittenModels(), warnings::add).complete(fragment)
        return warnings.filterNot { it.startsWith("The build could not probe") }
    }

    private fun refusalOf(
        overrides: Map<String, String>,
        fragment: Manifest,
        loader: ClassLoader = javaClass.classLoader,
    ): String = assertThrows<IllegalStateException> { warningsOf(overrides, fragment, loader) }.message.orEmpty()

    /** [block] with a class loader over a jar named [name] that packages [overrides], as an api module's does. */
    private fun <T> packaging(dir: File, name: String, overrides: Map<String, String>, block: (ClassLoader) -> T): T {
        val jar = File(dir, name)
        val staging = File(dir, "staging-$name")
        SchemaOverrideResources.write(overrides, staging)
        ZipOutputStream(jar.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry(SchemaOverrideResources.RESOURCE))
            zip.write(File(staging, SchemaOverrideResources.RESOURCE).readBytes())
            zip.closeEntry()
        }
        return URLClassLoader(arrayOf(jar.toURI().toURL()), javaClass.classLoader).use(block)
    }

    @Test
    fun `every key of the module's own that is no property's should be refused by name, in the keys' order`() {
        val refusal = refusalOf(
            mapOf(
                key(BaseState::class.java, "extras") to SENSITIVE,
                key(BaseState::class.java, "") to SENSITIVE,
                key(BaseState::class.java, "Extra") to SENSITIVE,
                key(String::class.java, "bytes") to SENSITIVE,
            ),
            stateFragment(BaseState::class.java),
        )
        refusal.assert().startsWith("Schema overrides that match no property: ").contains("x-wow-sensitive")
        val named = listOf(
            key(String::class.java, "bytes"),
            key(BaseState::class.java, "") + ":",
            key(BaseState::class.java, "Extra"),
            key(BaseState::class.java, "extras"),
        ).map { refusal.indexOf(it) }
        named.assert().doesNotContain(-1).isSorted()
        refusal.assert().contains("${BaseState::class.java.name} declares no property \"extras\"")
    }

    @Test
    fun `a subclass's key of an inherited property should be refused with the declaring class's`() {
        refusalOf(mapOf(key(SubState::class.java, "extra") to SENSITIVE), stateFragment(SubState::class.java)).assert()
            .contains(
                "${key(SubState::class.java, "extra")}: ${BaseState::class.java.name} declares the property " +
                    "\"extra\", so its key is ${key(BaseState::class.java, "extra")}",
            )
        val right = mapOf(key(BaseState::class.java, "extra") to SENSITIVE)
        warningsOf(right, stateFragment(SubState::class.java)).assert().isEmpty()
        val completed = SchemaIntrospector(javaClass.classLoader, right).complete(stateFragment(SubState::class.java))
        val extra = (defOf(completed, SubState::class.java)["properties"] as Map<*, *>)["extra"] as Map<*, *>
        (extra["properties"] as Map<*, *>).keys.assert().containsExactly("cardNumber")
    }

    @Test
    fun `a write-only property's key by a subclass should be refused with the declaring class's`() {
        refusalOf(mapOf(key(SubCommand::class.java, "secret") to SENSITIVE), commandFragment(SubCommand::class.java))
            .assert().contains(key(SubCommand::class.java, "secret"), key(BaseCommand::class.java, "secret"))
        warningsOf(mapOf(key(BaseCommand::class.java, "secret") to SENSITIVE), commandFragment(SubCommand::class.java))
            .assert().isEmpty()
    }

    @Test
    fun `a key by the JSON name of a renamed property should be refused with its declared name's`() {
        val wire = key(RenamedState::class.java, "order_no")
        val declared = key(RenamedState::class.java, "number")
        val fragment = stateFragment(RenamedState::class.java)
        refusalOf(mapOf(wire to SENSITIVE), fragment).assert()
            .contains("$wire: \"order_no\" is the JSON name of the property \"number\", so its key is $declared")
        warningsOf(mapOf(declared to SENSITIVE), fragment).assert().isEmpty()
    }

    @Test
    fun `a key of a property Wow's JSON ignores should be refused`() {
        val ignored = key(IgnoringState::class.java, "secret")
        refusalOf(mapOf(ignored to SENSITIVE), stateFragment(IgnoringState::class.java)).assert()
            .contains("$ignored: ${IgnoringState::class.java.name} declares no property \"secret\"")
    }

    @Test
    fun `an unused key the build cannot tell is wrong should warn by name, not fail`() {
        val unused = mapOf(
            Unheld::class.java.name to STRING,
            key(Unheld::class.java, "note") to STRING,
            key(Titled::class.java, "title") to STRING,
            // Write-only: read by a member of its class, and written by none.
            key(BaseCommand::class.java, "secret") to STRING,
            // Jackson refuses to describe its class, so nothing says whether it has such a property.
            key(Conflicting::class.java, "third") to STRING,
            "com.example.Missing" to STRING,
            "com.example.Missing#id" to STRING,
        )
        val warnings = warningsOf(unused, stateFragment(PlainState::class.java))
        warnings.map { it.substringAfter("The schema override ").substringBefore(" in wow { schemaOverrides }") }
            .assert().containsExactlyElementsOf(unused.keys.sorted())
        warnings.forEach { it.assert().contains("never applied in this module") }
        warnings.filter { "the build has no class com.example.Missing" in it }.assert().hasSize(2)
    }

    @Test
    fun `a key a schema is written by or a stop is lifted for should not be told of`() {
        // A class of a shape no schema generation takes, of a response, which nothing reads back.
        val filtered = responseFragment(FilteredResponse::class.java)
        refusalOf(emptyMap(), filtered).assert().contains("@JsonFilter")
        warningsOf(mapOf(Filtered::class.java.name to OBJECT), filtered).assert().isEmpty()
        warningsOf(mapOf(key(FilteredResponse::class.java, "item") to OBJECT), filtered).assert().isEmpty()
        // A property of a serializer of its own.
        val serialized = key(SerializedState::class.java, "no")
        warningsOf(mapOf(serialized to STRING), stateFragment(SerializedState::class.java)).assert().isEmpty()
        // The class of an any-getter's values, which only a generation of its own describes.
        val open = responseFragment(OpenResponse::class.java)
        refusalOf(emptyMap(), open).assert().contains(Coded::class.java.name)
        warningsOf(mapOf(Coded::class.java.name to STRING), open).assert().isEmpty()
        // A boxed value class or @JsonValue class is applied when its own key is declared; an unboxed value class
        // holding an own class is applied when the held class's key is declared.
        warningsOf(mapOf(Wrapping::class.java.name to OBJECT), responseFragment(WrappingResponse::class.java))
            .assert().isEmpty()
        warningsOf(mapOf(Filtered::class.java.name to OBJECT), responseFragment(DirectWrappingResponse::class.java))
            .assert().isEmpty()
        warningsOf(mapOf(Valued::class.java.name to OBJECT), responseFragment(ValuedResponse::class.java))
            .assert().isEmpty()
    }

    @Test
    fun `a renamed property's stop should be lifted by its declared name alone, as its schema is`() {
        val declared = mapOf(key(FormattedState::class.java, "openedAt") to """{"type":"number"}""")
        warningsOf(declared, stateFragment(FormattedState::class.java)).assert().isEmpty()
        refusalOf(
            mapOf(key(FormattedState::class.java, "opened_at") to """{"type":"number"}"""),
            stateFragment(FormattedState::class.java),
        ).assert().contains("${FormattedState::class.java.name}.opened_at", "@JsonFormat(shape = NUMBER)")
    }

    @Test
    fun `a type's key that a property's stands before should warn as unapplied unless used elsewhere`() {
        val pay = key(PayState::class.java, "pay")
        warningsOf(
            mapOf(pay to OBJECT, OpenPay::class.java.name to OBJECT),
            responseFragment(PayState::class.java),
        ).single().assert().contains(OpenPay::class.java.name, "never applied in this module")
        // Held elsewhere too, the type's key stands there and both keys are applied.
        warningsOf(
            mapOf(key(PairOfPays::class.java, "pay") to OBJECT, OpenPay::class.java.name to OBJECT),
            responseFragment(PairOfPays::class.java),
        ).assert().isEmpty()
    }

    @Test
    fun `an api jar's key that is no property's should warn naming the jar and the right key, not fail`(
        @TempDir dir: File,
    ) {
        val packaged = mapOf(
            key(SubState::class.java, "extra") to OBJECT,
            key(SubState::class.java, "extras") to OBJECT,
        )
        val warnings = packaging(dir, "orders-api-1.0.0.jar", packaged) { loader ->
            warningsOf(emptyMap(), stateFragment(SubState::class.java), loader)
        }
        warnings.assert().hasSize(2)
        warnings.forEach { it.assert().contains("orders-api-1.0.0.jar!/${SchemaOverrideResources.RESOURCE}") }
        warnings.first().assert()
            .contains(key(SubState::class.java, "extra") + ",", "its key is ${key(BaseState::class.java, "extra")}")
        warnings.last().assert().contains("${SubState::class.java.name} declares no property \"extras\"")
    }

    @Test
    fun `an api jar's key this module does not use should say nothing`(@TempDir dir: File) {
        val packaged = mapOf(
            Unheld::class.java.name to STRING,
            key(Unheld::class.java, "note") to STRING,
            "com.example.Missing" to STRING,
            "com.example.Missing#id" to STRING,
        )
        packaging(dir, "shared-api-1.0.0.jar", packaged) { loader ->
            warningsOf(emptyMap(), stateFragment(PlainState::class.java), loader)
        }.assert().isEmpty()
    }

    @Test
    fun `a wrong key an api jar holds and the module declares too should be refused as the module's own`(
        @TempDir dir: File,
    ) {
        val wrong = key(SubState::class.java, "extra")
        packaging(dir, "orders-api-1.0.0.jar", mapOf(wrong to OBJECT)) { loader ->
            refusalOf(mapOf(wrong to SENSITIVE), stateFragment(SubState::class.java), loader).assert()
                .contains(wrong, key(BaseState::class.java, "extra")).doesNotContain("orders-api-1.0.0.jar")
        }
    }

    @Test
    fun `a value-class or map-key type override ignored by the generator should warn, while a boxed value class applies`() {
        val cardOverride = mapOf(CardNumber::class.java.name to SENSITIVE_STRING)
        // Direct, nested, nullable, and map-key uses of an unboxed String value class do not consult the override.
        listOf(
            DirectCardState::class.java,
            NestedCardState::class.java,
            NullableCardState::class.java,
            MapKeyCardState::class.java,
        ).forEach { state ->
            val warnings = warningsOf(cardOverride, stateFragment(state))
            warnings.single().assert().contains(CardNumber::class.java.name, "never applied in this module")
        }
        warningsOf(mapOf(BillingCard::class.java.name to SENSITIVE_STRING), stateFragment(NestedCardState::class.java))
            .single().assert().contains(BillingCard::class.java.name, "never applied in this module")
        val nestedSchema =
            SchemaIntrospector(javaClass.classLoader, cardOverride).complete(stateFragment(NestedCardState::class.java))
        val nestedCardProp = (
            defOf(nestedSchema, NestedCardState::class.java)["properties"] as Map<*, *>
            )["card"] as Map<*, *>
        nestedCardProp.containsKey("x-wow-sensitive").assert().isFalse()

        // Write-only value-class properties on route requests and responses also do not consult CardNumber's override.
        listOf(
            requestFragment(WriteOnlyCardPayload::class.java),
            responseFragment(WriteOnlyCardPayload::class.java),
        ).forEach { fragment ->
            warningsOf(cardOverride, fragment).single().assert()
                .contains(CardNumber::class.java.name, "never applied in this module")
        }
        val directSchema =
            SchemaIntrospector(javaClass.classLoader, cardOverride).complete(stateFragment(DirectCardState::class.java))
        val cardProp = (
            defOf(directSchema, DirectCardState::class.java)["properties"] as Map<*, *>
            )["card"] as Map<*, *>
        cardProp.containsKey("x-wow-sensitive").assert().isFalse()

        // Enum map keys also do not consult schemaOverrides.
        val enumWarnings = warningsOf(
            mapOf(KeyKind::class.java.name to """{"type":"string","enum":["A","B"]}"""),
            stateFragment(MapKeyEnumState::class.java),
        )
        enumWarnings.single().assert().contains(KeyKind::class.java.name, "never applied in this module")

        // Boxed inside a List, CardNumber's class override IS applied cleanly without warning.
        warningsOf(cardOverride, stateFragment(ListCardState::class.java)).assert().isEmpty()
        val listSchema =
            SchemaIntrospector(javaClass.classLoader, cardOverride).complete(stateFragment(ListCardState::class.java))
        defOf(listSchema, CardNumber::class.java).containsKey("x-wow-sensitive").assert().isTrue()
    }

    @Test
    fun `an override of the type of a property that lists its own subtypes should warn`() {
        val declared = mapOf(Pass::class.java.name to SENSITIVE)
        val fragment = stateFragment(ListedPassState::class.java)
        warningsOf(declared, fragment).single().assert()
            .contains(Pass::class.java.name, "never applied in this module")
        val completed = SchemaIntrospector(javaClass.classLoader, declared).complete(fragment)
        val alternatives = propertyOf(completed, ListedPassState::class.java, "pass")["anyOf"] as List<*>
        (alternatives.single() as Map<*, *>)["x-wow-class"].assert().isEqualTo(RoundPass::class.java.name)
        completed.defs.toString().assert().doesNotContain("x-wow-sensitive")
        // The key of the subtype it is written as, or of the property itself, is applied.
        warningsOf(mapOf(RoundPass::class.java.name to SENSITIVE), fragment).assert().isEmpty()
        warningsOf(mapOf(key(ListedPassState::class.java, "pass") to SENSITIVE), fragment).assert().isEmpty()
    }

    @Test
    fun `an override of a value class that is a collection or a map should apply where a container boxes it`() {
        val sensitive = mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "confidential"))
        val declared = mapOf(
            CardNumbers::class.java.name to SENSITIVE_STRINGS,
            CardsByOwner::class.java.name to SENSITIVE_VALUES,
        )
        val numbers = Manifest.refSchema(keyOf(CardNumbers::class.java))
        val byOwner = Manifest.refSchema(keyOf(CardsByOwner::class.java))
        val completed = SchemaIntrospector(javaClass.classLoader, declared)
            .complete(stateFragment(BoxedCardsState::class.java))
        listOf(
            Triple("listed", "items", numbers),
            Triple("nullable", "items", mapOf("anyOf" to listOf(mapOf("type" to "null"), numbers))),
            // Without the override the build stops here, asking for it.
            Triple("named", "additionalProperties", numbers),
            Triple("owned", "items", byOwner),
        ).forEach { (property, keyword, held) ->
            propertyOf(completed, BoxedCardsState::class.java, property)[keyword].assert().describedAs(property)
                .isEqualTo(held)
        }
        completed.defs[keyOf(CardNumbers::class.java)].assert()
            .isEqualTo(mapOf("type" to "array", "items" to sensitive))
        completed.defs[keyOf(CardsByOwner::class.java)].assert()
            .isEqualTo(mapOf("type" to "object", "additionalProperties" to sensitive))
        warningsOf(declared, stateFragment(BoxedCardsState::class.java)).assert().isEmpty()
        warningsOf(mapOf(CardNumbers::class.java.name to SENSITIVE_STRINGS), stateFragment(WalletState::class.java))
            .assert().isEmpty()
    }

    @Test
    fun `an override of a value class that is a collection should warn where the JVM holds what it holds`() {
        val declared = mapOf(CardNumbers::class.java.name to SENSITIVE_STRINGS)
        val fragment = stateFragment(UnboxedWalletState::class.java)
        warningsOf(declared, fragment).single().assert()
            .contains(CardNumbers::class.java.name, "never applied in this module")
        SchemaIntrospector(javaClass.classLoader, declared).complete(fragment).defs.toString().assert()
            .doesNotContain("x-wow-sensitive")
    }

    @Test
    fun `an override of a map's values should warn where the map's own override says them`() {
        val note = Note::class.java.name
        listOf(
            key(NotesState::class.java, "notes") to stateFragment(NotesState::class.java),
            Notebook::class.java.name to stateFragment(NotebooksState::class.java),
        ).forEach { (map, fragment) ->
            val declared = mapOf(map to STRING_VALUES, note to SENSITIVE)
            warningsOf(declared, fragment).single().assert().contains(note, "never applied in this module")
            // Nor is it left among the definitions, where nothing would refer to it.
            SchemaIntrospector(javaClass.classLoader, declared).complete(fragment).defs.toString().assert()
                .doesNotContain("x-wow-sensitive")
            // One that says nothing of the values leaves them to their class's.
            warningsOf(mapOf(map to OBJECT, note to SENSITIVE), fragment).assert().describedAs(map).isEmpty()
        }
    }

    @Test
    fun `a property override on an unwrapped property or a platform bean should be refused even when reachable`() {
        val unwrappedKey = key(UnwrappedOrderState::class.java, "payment")
        refusalOf(mapOf(unwrappedKey to SENSITIVE), stateFragment(UnwrappedOrderState::class.java)).assert()
            .contains(unwrappedKey, "@JsonUnwrapped", UnwrappedPayment::class.java.name)
        // Declaring the unwrapped member's type or its inner property works with no warning.
        val paymentOverride = mapOf(
            UnwrappedPayment::class.java.name to """{"type":"object","properties":{"id":{"type":"string"},""" +
                """"card":{"type":"string","x-wow-sensitive":{"level":"confidential"}}}}""",
        )
        warningsOf(paymentOverride, stateFragment(UnwrappedOrderState::class.java)).assert().isEmpty()
        warningsOf(
            mapOf(key(UnwrappedPayment::class.java, "card") to SENSITIVE),
            stateFragment(UnwrappedOrderState::class.java),
        ).assert().isEmpty()

        // Unwrapped map/platform properties cannot be declared by type, so refusal advises dropping @JsonUnwrapped.
        val unwrappedMapKey = key(UnwrappedMapState::class.java, "notes")
        refusalOf(mapOf(unwrappedMapKey to SENSITIVE), responseFragment(UnwrappedMapState::class.java)).assert()
            .contains(unwrappedMapKey, "@JsonUnwrapped", "drop @JsonUnwrapped").doesNotContain("java.util.Map")

        // Setter-only @JsonUnwrapped properties report their parameter type rather than void.
        val setterUnwrappedKey = key(SetterUnwrappedState::class.java, "payment")
        refusalOf(mapOf(setterUnwrappedKey to SENSITIVE), requestFragment(SetterUnwrappedState::class.java)).assert()
            .contains(setterUnwrappedKey, "@JsonUnwrapped", UnwrappedPayment::class.java.name).doesNotContain("void")

        // Platform bean property keys (kotlin.Pair#first) are never applied and must be refused even when Pair is held.
        val pairKey = key(Pair::class.java, "first")
        refusalOf(mapOf(pairKey to SENSITIVE), stateFragment(PairState::class.java)).assert().contains(pairKey)
    }

    @Test
    fun `an unused override on a class with an unresolvable member type should not crash with LinkageError`(
        @TempDir dir: File,
    ) {
        val holderName = HolderWithMissingDep::class.java.name
        val missingName = MissingDep::class.java.name
        val holderResource = holderName.replace('.', '/') + ".class"
        val holderBytes = checkNotNull(javaClass.classLoader.getResourceAsStream(holderResource)).use { it.readBytes() }
        val withholdingLoader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> = when (name) {
                missingName -> throw ClassNotFoundException(name)
                holderName -> findLoadedClass(name) ?: defineClass(name, holderBytes, 0, holderBytes.size).also {
                    if (resolve) resolveClass(it)
                }
                else -> super.loadClass(name, resolve)
            }
        }
        val key = "$holderName#dep"
        // Jar-contributed override on an unlinkable unused class stays silent instead of crashing.
        val jar = File(dir, "optional-api-1.0.0.jar")
        val staging = File(dir, "staging-optional")
        SchemaOverrideResources.write(mapOf(key to OBJECT), staging)
        ZipOutputStream(jar.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry(SchemaOverrideResources.RESOURCE))
            zip.write(File(staging, SchemaOverrideResources.RESOURCE).readBytes())
            zip.closeEntry()
        }
        URLClassLoader(arrayOf(jar.toURI().toURL()), withholdingLoader).use { loader ->
            warningsOf(emptyMap(), stateFragment(PlainState::class.java), loader).assert().isEmpty()
        }
        // Explicit override on the same unlinkable unused class warns instead of crashing.
        val explicitWarnings = warningsOf(
            mapOf(key to OBJECT),
            stateFragment(PlainState::class.java),
            withholdingLoader,
        )
        explicitWarnings.single().assert().contains(key, "never applied in this module")
    }

    private companion object {
        const val STRING = """{"type":"string"}"""
        const val SENSITIVE_STRING = """{"type":"string","x-wow-sensitive":{"level":"confidential"}}"""
        const val STRING_VALUES = """{"type":"object","additionalProperties":$STRING}"""
        const val SENSITIVE_STRINGS = """{"type":"array","items":$SENSITIVE_STRING}"""
        const val SENSITIVE_VALUES = """{"type":"object","additionalProperties":$SENSITIVE_STRING}"""
        const val OBJECT = """{"type":"object"}"""
        const val SENSITIVE = """{"type":"object","properties":{"cardNumber":""" +
            """{"type":"string","x-wow-sensitive":{"level":"confidential"}}}}"""
    }
}
