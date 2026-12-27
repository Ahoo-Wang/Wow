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

import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.commandFragment
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.eventFragment
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.NestedUnwrapping
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

data class UnwrappedHome(
    @field:Sensitive(SensitivityLevel.CONFIDENTIAL)
    val street: String,
    val zip: String,
    val note: String? = null,
)

/** A state that writes its home's properties as its own, each with a prefix. */
data class PrefixedHome(val sku: String, @get:JsonUnwrapped(prefix = "home_") val home: UnwrappedHome)

/** A state that writes them with a suffix, beside an unwrapped member without either. */
data class SuffixedHome(
    val sku: String,
    @get:JsonUnwrapped(suffix = "_work") val work: UnwrappedHome,
    @get:JsonUnwrapped val address: Address,
)

data class UnwrappedOffice(val floor: String, @get:JsonUnwrapped(prefix = "site_") val site: UnwrappedHome)

/** A state that unwraps a type which unwraps one of its own: Jackson reads both prefixes. */
data class NestedPrefixes(val sku: String, @get:JsonUnwrapped(prefix = "office_") val office: UnwrappedOffice)

/** A type of no property of its own but an unwrapped one. */
data class OnlyUnwrapped(@get:JsonUnwrapped(prefix = "x_") val home: UnwrappedHome)

/** A type that requires nothing. */
data class OptionalHome(val street: String? = null)

/** A state that unwraps both, with prefixes. */
data class UnwrappedLayers(
    val sku: String,
    @get:JsonUnwrapped(prefix = "a_") val layer: OnlyUnwrapped,
    @get:JsonUnwrapped(prefix = "o_") val optional: OptionalHome,
)

/** A type with a property whose name is the prefix below and another property's name. */
data class PrefixClash(val a: String, val xa: String)

/** A state that writes them with that prefix: `xa` of `a`, `xxa` of `xa`. */
data class ClashingPrefix(val sku: String, @get:JsonUnwrapped(prefix = "x") val clash: PrefixClash)

data class UoAlphaPart(val alphaField: String)

data class UoZuluPart(val zuluField: String)

/** A state that declares its unwrapped members zulu first. */
data class UoZuluFirst(@get:JsonUnwrapped val uoZulu: UoZuluPart, @get:JsonUnwrapped val uoAlpha: UoAlphaPart)

/** The same members, alpha first: the JVM lists both classes' getters in the order of the first one loaded. */
data class UoAlphaFirst(@get:JsonUnwrapped val uoAlpha: UoAlphaPart, @get:JsonUnwrapped val uoZulu: UoZuluPart)

/** Marked on its fields, zulu first: a field keeps its place in the class file. */
data class UoFieldsZuluFirst(@field:JsonUnwrapped val uoZulu: UoZuluPart, @field:JsonUnwrapped val uoAlpha: UoAlphaPart)

/** Declared mike (getter), zulu (field), alpha (getter): the field's part first, then the getters' by name. */
data class UoMixed(
    @get:JsonUnwrapped val uoMike: UoMikePart,
    @field:JsonUnwrapped val uoZulu: UoZuluPart,
    @get:JsonUnwrapped val uoAlpha: UoAlphaPart,
)

data class UoMikePart(val mikeField: String)

/**
 * An unwrapped member's type lists its properties in an `allOf` part, named as Jackson writes them: with the member's
 * prefix and suffix, its `required` names as well as its `properties` (#7405), at every depth.
 */
class UnwrappedMembersTest {
    private fun schemaOf(type: Class<*>): Map<String, Any?> =
        defOf(SchemaIntrospector(javaClass.classLoader).complete(stateFragment(type)), type)

    /**
     * The schema of [type] as a service route's request, which Wow's JSON reads: a state, an event or a command of an
     * unwrapped member with a prefix around one of its type's own stops the generation (#7439, [NestedUnwrapping]),
     * since Jackson writes it otherwise than it reads it, and a request body is described as it is read.
     */
    private fun requestSchemaOf(type: Class<*>): Map<String, Any?> = routeSchemaOf(type, request = type)

    /** The schema of [type], which a service route of [request] and [response] holds beside what [payloads] holds. */
    private fun routeSchemaOf(
        type: Class<*>,
        request: Class<*>? = null,
        response: Class<*>? = null,
        payloads: Manifest = stateFragment(PrefixedHome::class.java),
    ): Map<String, Any?> {
        val route = ServiceRouteManifest(
            name = "move",
            route = RouteManifest("POST", "/shop/moves"),
            request = request?.let { mapOf("\$ref" to schemaRef(it.name)) },
            response = response?.let { mapOf("\$ref" to schemaRef(it.name)) },
        )
        val fragment = payloads.let { manifest ->
            manifest.copyWith(contexts = manifest.contexts.map { it.copyWith(routes = listOf(route)) })
        }
        return defOf(SchemaIntrospector(javaClass.classLoader).complete(fragment), type)
    }

    /** What Wow's JSON writes of [value]: its properties' names, and those it writes whatever their values. */
    private fun written(value: Any): Set<String> =
        StateJson.mapper.readTree(StateJson.mapper.writeValueAsString(value)).propertyNames().toSet()

    /** The names [schema] and each of its `allOf` parts list as properties. */
    private fun declared(schema: Map<*, *>): Set<String> =
        (schema["properties"] as? Map<*, *>).orEmpty().keys.map { it as String }.toSet() +
            (schema["allOf"] as? List<*>).orEmpty().flatMap { declared(it as Map<*, *>) }

    /** The names [schema] and each of its `allOf` parts require. */
    private fun required(schema: Map<*, *>): Set<String> =
        (schema["required"] as? List<*>).orEmpty().map { it as String }.toSet() +
            (schema["allOf"] as? List<*>).orEmpty().flatMap { required(it as Map<*, *>) }

    /** The property schema named [name], in [schema] or one of its `allOf` parts. */
    private fun property(schema: Map<*, *>, name: String): Map<*, *>? =
        (schema["properties"] as? Map<*, *>)?.get(name) as? Map<*, *>
            ?: (schema["allOf"] as? List<*>).orEmpty().firstNotNullOfOrNull { property(it as Map<*, *>, name) }

    @Test
    fun `a prefixed member requires its properties by the names Jackson writes`() {
        val schema = schemaOf(PrefixedHome::class.java)
        // Every property written but the nullable note, which a value without one leaves out.
        val written = written(PrefixedHome("s", UnwrappedHome("Main St", "100", "n")))
        written.assert().containsExactlyInAnyOrder("sku", "home_street", "home_zip", "home_note")
        declared(schema).assert().containsExactlyInAnyOrderElementsOf(written)
        required(schema).assert().containsExactlyInAnyOrder("sku", "home_street", "home_zip")
        written(PrefixedHome("s", UnwrappedHome("Main St", "100"))).assert().containsAll(required(schema))
        // The sensitive value keeps its keyword under its written name, where a mask path reaches it.
        property(schema, "home_street")!!["x-wow-sensitive"].assert().isEqualTo(mapOf("level" to "confidential"))
    }

    @Test
    fun `a suffixed member requires its properties with the suffix, and an unwrapped one as declared`() {
        val schema = schemaOf(SuffixedHome::class.java)
        val written = written(SuffixedHome("s", UnwrappedHome("Main St", "100", "n"), Address("c", "z")))
        declared(schema).assert().containsExactlyInAnyOrderElementsOf(written)
        required(schema).assert()
            .containsExactlyInAnyOrder("sku", "street_work", "zip_work", "city", "zip")
        written.assert().containsAll(required(schema))
    }

    @Test
    fun `an unwrapped type's own unwrapped member is required with both prefixes, as Wow's JSON reads it`() {
        val schema = requestSchemaOf(NestedPrefixes::class.java)
        val value = NestedPrefixes("s", UnwrappedOffice("3", UnwrappedHome("Main St", "100")))
        val names = mapOf(
            "sku" to "s",
            "office_floor" to "3",
            "office_site_street" to "Main St",
            "office_site_zip" to "100",
        )
        // Jackson reads the inner names with both prefixes (it writes them with the inner one alone, which it does not
        // read back: Jackson's own, outside what the schema can describe of a value read and written alike).
        StateJson.mapper.readValue(StateJson.mapper.writeValueAsString(names), NestedPrefixes::class.java)
            .assert().isEqualTo(value)
        declared(schema).assert().containsExactlyInAnyOrderElementsOf(names.keys + "office_site_note")
        required(schema).assert().containsExactlyInAnyOrderElementsOf(names.keys)
    }

    @Test
    fun `a part that lists no properties or requires nothing keeps what it lists`() {
        val schema = requestSchemaOf(UnwrappedLayers::class.java)
        declared(schema).assert()
            .containsExactlyInAnyOrder("sku", "a_x_street", "a_x_zip", "a_x_note", "o_street")
        required(schema).assert().containsExactlyInAnyOrder("sku", "a_x_street", "a_x_zip")
    }

    @Test
    fun `a property whose new name is another's old one keeps both, as Jackson writes them`() {
        val schema = schemaOf(ClashingPrefix::class.java)
        val written = written(ClashingPrefix("s", PrefixClash("1", "2")))
        written.assert().containsExactlyInAnyOrder("sku", "xa", "xxa")
        declared(schema).assert().containsExactlyInAnyOrderElementsOf(written)
        required(schema).assert().containsExactlyInAnyOrderElementsOf(written)
    }

    @Test
    fun `flattens unwrapped members into sorted properties without allOf, whatever the JVM's order (#9841)`() {
        // UoZuluFirst is loaded first: its constant pool fixes the order of the getters' names for both, zulu first.
        val orders = listOf(
            UoZuluFirst::class.java,
            UoAlphaFirst::class.java,
            UoFieldsZuluFirst::class.java,
            UoMixed::class.java,
        ).associate { type ->
            val schema = schemaOf(type)
            schema.containsKey("allOf").assert().describedAs(type.simpleName).isFalse()
            type.simpleName to (schema["properties"] as Map<*, *>).keys.toList()
        }
        orders.assert().isEqualTo(
            mapOf(
                "UoZuluFirst" to listOf("alphaField", "zuluField"),
                "UoAlphaFirst" to listOf("alphaField", "zuluField"),
                "UoFieldsZuluFirst" to listOf("alphaField", "zuluField"),
                "UoMixed" to listOf("alphaField", "mikeField", "zuluField"),
            ),
        )
    }

    private fun refusalOf(fragment: Manifest, declared: Map<String, String> = emptyMap()): String? = runCatching {
        SchemaIntrospector(javaClass.classLoader, declared).complete(fragment)
    }.exceptionOrNull()?.message

    @ParameterizedTest(name = "{0}")
    @MethodSource("nullable")
    fun `an unwrapped member that may be null is refused in a state, an event and a command (#10409)`(row: Nullable) {
        val fragments = listOf(stateFragment(row.type), eventFragment(row.type), commandFragment(row.type))
        listOf("state", "event", "command").zip(fragments).forEach { (payload, fragment) ->
            refusalOf(fragment, row.declared).assert().describedAs("${row.type.simpleName} as $payload").isNotNull()
                .contains("Unwrapped members that may be null", "(${row.member})", "a type that is never null")
                .contains("a reader of its own", "a new @Revision with an @Upgrade", "a rebuild of its snapshots")
        }
    }

    @Test
    fun `a command's write-only one is refused, which its body carries to the node that runs it`() {
        refusalOf(commandFragment(NuWriteOnly::class.java)).assert().isNotNull()
            .contains("Unwrapped members that may be null", "(${NuWriteOnly::class.java.name}#home)")
    }

    @Test
    fun `an unwrapped member that is null is written as nothing and does not read back as null`() {
        val required = StateJson.mapper.writeValueAsString(NuGetter("s", null))
        required.assert().isEqualTo("""{"sku":"s"}""")
        runCatching { StateJson.mapper.readValue(required, NuGetter::class.java) }.isFailure.assert().isTrue()
        val optional = StateJson.mapper.writeValueAsString(NuOptional("s", null))
        optional.assert().isEqualTo("""{"sku":"s"}""")
        StateJson.mapper.readValue(optional, NuOptional::class.java).assert().isEqualTo(NuOptional("s", NuNote()))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("readBack")
    fun `one that reads back as null builds in a state, an event and a command`(value: Any, declared: Boolean) {
        val type = value.javaClass
        val schemas = if (declared) mapOf(type.name to ANY_OBJECT) else emptyMap()
        val fragments = listOf(stateFragment(type), eventFragment(type), commandFragment(type))
        listOf("state", "event", "command").zip(fragments).forEach { (payload, fragment) ->
            refusalOf(fragment, schemas).assert().describedAs(payload).isNull()
        }
        StateJson.mapper.readValue(StateJson.mapper.writeValueAsString(value), type).assert().isEqualTo(value)
    }

    @Test
    fun `an unwrapped polymorphic member whose non-null value Jackson cannot write is refused when declared (#10389)`() {
        val schemas = mapOf(NuKindHolder::class.java.name to ANY_OBJECT)
        listOf(
            "state" to stateFragment(NuKindHolder::class.java),
            "event" to eventFragment(NuKindHolder::class.java),
            "command" to commandFragment(NuKindHolder::class.java),
        ).forEach { (payload, fragment) ->
            refusalOf(fragment, schemas).assert().describedAs(payload).isNotNull().contains(
                "Declared types whose JSON Wow's JSON cannot write and read back",
                NuKindHolder::class.java.name,
            )
        }
    }

    @Test
    fun `what is never null or never read back builds, and requires what it did`() {
        required(schemaOf(NuOfJava::class.java)).assert().containsExactlyInAnyOrder("sku", "street", "zip")
        val nonNull = SchemaIntrospector(javaClass.classLoader).complete(stateFragment(NuOfNonNull::class.java))
        val held = (defOf(nonNull, NuOfNonNull::class.java)["properties"] as Map<*, *>)["held"] as Map<*, *>
        val heldTarget = nonNull.defs.getValue(Manifest.schemaKey(held["\$ref"] as String)) as Map<*, *>
        required(heldTarget).assert().containsExactlyInAnyOrder("sku", "street", "zip")
        required(schemaOf(NuDisabled::class.java)).assert().containsExactly("sku")
        required(schemaOf(NuComputed::class.java)).assert().containsExactlyInAnyOrder("sku", "street", "zip")
    }

    @Test
    fun `a response's names of an unwrapped member that may be null are declared and not required`() {
        val names = mapOf(
            NuGetter::class.java to (setOf("sku") to setOf("street", "zip")),
            NuField::class.java to (setOf("sku") to setOf("home_street", "home_zip")),
            NuInner::class.java to (setOf("id", "sku") to setOf("street", "zip")),
            JavaUnwrappedHome::class.java to (emptySet<String>() to setOf("sku", "street", "zip")),
        )
        names.forEach { (type, expected) ->
            val (always, maybe) = expected
            val schema = routeSchemaOf(type, response = type)
            declared(schema).assert().describedAs(type.simpleName).isEqualTo(always + maybe)
            required(schema).assert().describedAs(type.simpleName).isEqualTo(always)
        }
    }

    @Test
    fun `a request's names of an unwrapped member that may be null stay required, as Wow's JSON reads them`() {
        val type = NuGetter::class.java
        required(requestSchemaOf(type)).assert().containsExactlyInAnyOrder("sku", "street", "zip")
        // One a response holds too: a client may not leave out what the port refuses.
        required(routeSchemaOf(type, request = type, response = type)).assert()
            .containsExactlyInAnyOrder("sku", "street", "zip")
        required(routeSchemaOf(type, request = NuHolder::class.java, response = type)).assert()
            .containsExactlyInAnyOrder("sku", "street", "zip")
    }

    @Test
    fun `a response's names stay required in a class a state, an event or a command holds too`() {
        val type = NuComputed::class.java
        required(routeSchemaOf(type, response = type)).assert().containsExactly("sku")
        listOf(stateFragment(type), eventFragment(type), commandFragment(type)).forEach { payloads ->
            required(routeSchemaOf(type, response = type, payloads = payloads)).assert()
                .containsExactlyInAnyOrder("sku", "street", "zip")
        }
    }

    /** A payload of [type] that holds the [member] named by its class, with the schemas the module [declared]. */
    class Nullable(val type: Class<*>, val member: String, val declared: Map<String, String> = emptyMap()) {
        override fun toString(): String = type.simpleName + if (declared.isEmpty()) "" else ", ${declared.keys} declared"
    }

    private companion object {
        const val ANY_OBJECT = """{"type":"object"}"""

        /** Payloads that read back, a null one but for the given, with whether the class's schema has to be declared. */
        @JvmStatic
        fun readBack(): List<Arguments> {
            val held = NuGetter("s", null)
            return listOf(
                Arguments.of(NuOwnRead("s", null), false),
                Arguments.of(NuPropertyReader("i", held), false),
                Arguments.of(NuFieldReader("i", held), false),
                Arguments.of(NuElementReader("i", listOf(held)), false),
                Arguments.of(NuHandRead("i", held), false),
                Arguments.of(NuReadThenConverted("i", held), false),
                Arguments.of(NuComputedHolder("i"), false),
                Arguments.of(NuFlatConverted("s", null), false),
                Arguments.of(NuGivenConverted("s", NuHome("a", "b")), false),
                Arguments.of(NuMap("s", null), false),
                Arguments.of(NuMapConverted("s", null), false),
                Arguments.of(NuText("s", null), true),
                Arguments.of(NuList("s", null), true),
                Arguments.of(NuNumber("s", null), true),
                Arguments.of(NuTree("s", null), true),
            )
        }

        @JvmStatic
        fun nullable(): List<Nullable> {
            fun row(type: Class<*>, holder: Class<*> = type, name: String = "home", vararg declared: String) =
                Nullable(type, "${holder.name}#$name", declared.associateWith { ANY_OBJECT })

            val getter = NuGetter::class.java
            return listOf(
                row(getter),
                row(NuField::class.java),
                row(NuParameter::class.java),
                row(NuOptional::class.java, name = "note"),
                row(NuBody::class.java),
                row(NuBundled::class.java),
                row(JavaUnwrappedHome::class.java),
                // Where the payload holds it.
                row(NuInner::class.java, getter),
                row(NuElements::class.java, getter),
                row(NuSubtype::class.java, NuShape.Flat::class.java),
                row(NuInOptional::class.java, getter),
                row(NuRecursive::class.java, getter),
                // Whatever schema is declared: the payload's, the value's, the member's, its holder's.
                row(getter, declared = arrayOf(getter.name)),
                row(getter, declared = arrayOf(NuHome::class.java.name)),
                row(getter, declared = arrayOf("${getter.name}#home")),
                row(NuHolder::class.java, getter, declared = arrayOf(NuHolder::class.java.name)),
                row(NuHolder::class.java, getter, declared = arrayOf("${NuHolder::class.java.name}#held")),
                row(NuReadAs::class.java, name = "name", declared = arrayOf(NuName::class.java.name)),
                // Read by a converter, of the class it converts from.
                row(NuPropertyConverted::class.java, getter),
                row(NuElementConverted::class.java, getter),
                row(NuHolderConverted::class.java, getter),
                row(NuSelfConverted::class.java, getter),
                row(NuPlaceHolder::class.java, name = "place"),
                row(NuMemberConverted::class.java),
            )
        }
    }
}
