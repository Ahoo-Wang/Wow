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
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import jakarta.validation.constraints.AssertFalse
import jakarta.validation.constraints.AssertTrue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility
import me.ahoo.wow.manifest.tools.compat.SubtypeIds
import me.ahoo.wow.manifest.tools.generate.GenerationInputs
import me.ahoo.wow.manifest.tools.generate.ModelSchemaGenerator
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.schema.LeftOutMembers
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Canonical `$defs` spellings, `x-wow-type-id`, and new refusals introduced by #10484:
 * - empty classes emit `properties: {}` while `Map` / `ObjectNode` omit `properties`;
 * - one-value enums and `@AssertTrue`/`@AssertFalse` emit `enum`, reserving `const` strictly for type ids;
 * - unions always emit `anyOf` of `$ref`s with `x-wow-type-id` (including `default` for `defaultImpl`);
 * - unwrapped members flatten directly into the owner and refuse colliding wire property names;
 * - position-level `@JsonTypeInfo` / `Id.NONE` that says otherwise than the class inlines the object and refuses inline
 *   self-recursion; one that says the same refers to the class.
 */
class CanonicalManifestDefsTest {
    class EmptyClass

    data class EmptyHolder(val empty: EmptyClass, val bag: Map<String, String>)

    enum class SingleStringEnum { ONLY }

    enum class SingleIntEnum(@get:JsonValue val code: Int) { ONE(1) }

    data class EnumAndBoolHolder(
        val singleString: SingleStringEnum,
        val singleInt: SingleIntEnum,
        @field:AssertTrue val yes: Boolean,
        @field:AssertFalse val no: Boolean,
    )

    data class InnerA(val code: String)
    data class InnerB(val code: String)

    data class CollidesWithOwner(val code: String, @field:JsonUnwrapped val inner: InnerA)
    data class CollidesAcrossUnwrapped(
        @field:JsonUnwrapped val first: InnerA,
        @field:JsonUnwrapped val second: InnerB,
    )

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    data class SelfInlineNone(
        val id: String,
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
        val next: SelfInlineNone? = null,
    )

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    data class MutualA(
        val id: String,
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
        val b: MutualB? = null,
    )

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    data class MutualB(
        val id: String,
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
        val a: MutualA? = null,
    )

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    data class PlainRecursiveNode(val id: String, val next: PlainRecursiveNode? = null)

    data class InlineAtRootOfPlainRecursion(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
        val root: PlainRecursiveNode,
    )

    @JsonTypeInfo(
        use = JsonTypeInfo.Id.NAME,
        include = JsonTypeInfo.As.PROPERTY,
        property = "kind",
        defaultImpl = DefaultedUnion.Card::class,
    )
    sealed interface DefaultedUnion {
        @JsonTypeName("card")
        data class Card(val last4: String) : DefaultedUnion

        @JsonTypeName("cash")
        data class Cash(val note: String) : DefaultedUnion
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    sealed interface WrapperObjUnion {
        @JsonTypeName("only")
        data class Only(val amount: Int) : WrapperObjUnion
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
    sealed interface WrapperArrayUnion {
        @JsonTypeName("first")
        data class First(val label: String) : WrapperArrayUnion

        @JsonTypeName("second")
        data class Second(val count: Int) : WrapperArrayUnion
    }

    enum class SharedKind { FIXED, FLEX }

    @JsonTypeInfo(
        use = JsonTypeInfo.Id.NAME,
        include = JsonTypeInfo.As.EXISTING_PROPERTY,
        property = "kind",
    )
    sealed interface ComputedRefEnumUnion {
        val kind: SharedKind

        @JsonTypeName("FIXED")
        data class Fixed(val amount: Long) : ComputedRefEnumUnion {
            override val kind: SharedKind get() = SharedKind.FIXED
        }

        @JsonTypeName("FLEX")
        data class Flex(val note: String) : ComputedRefEnumUnion {
            override val kind: SharedKind get() = SharedKind.FLEX
        }
    }

    data class WrapperArrayAndRefEnumHolder(
        val array: WrapperArrayUnion,
        val computed: ComputedRefEnumUnion,
        val kind: SharedKind,
    )

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
    sealed interface ComputedExistingUnion {
        val kind: String

        @JsonTypeName("fixed")
        data class Fixed(val amount: Int) : ComputedExistingUnion {
            override val kind: String get() = "fixed"
        }
    }

    data class UnionHolder(
        val defaulted: DefaultedUnion,
        val wrapped: WrapperObjUnion,
        val computed: ComputedExistingUnion,
    )

    private fun complete(state: Class<*>): Manifest =
        SchemaIntrospector(javaClass.classLoader).complete(stateFragment(state))

    @Test
    fun `empty classes emit properties {} while maps omit properties and compat sees zero change`() {
        val completed = complete(EmptyHolder::class.java)
        val emptyDef = defOf(completed, EmptyClass::class.java)
        emptyDef["type"].assert().isEqualTo("object")
        emptyDef["properties"].assert().isEqualTo(emptyMap<String, Any?>())
        val holderProps = defOf(completed, EmptyHolder::class.java)["properties"] as Map<*, *>
        (holderProps["bag"] as Map<*, *>).containsKey("properties").assert().isFalse()

        val oldDefs = mapOf("s.Empty" to mapOf("type" to "object", "x-wow-class" to EmptyClass::class.java.name))
        val newDefs = mapOf(
            "s.Empty" to mapOf(
                "type" to "object",
                "properties" to emptyMap<String, Any?>(),
                "x-wow-class" to EmptyClass::class.java.name,
            ),
        )
        SchemaCompatibility(oldDefs, newDefs).compare("s", "#/\$defs/s.Empty", "#/\$defs/s.Empty").assert().isEmpty()
    }

    @Test
    fun `one-value enums and AssertTrue or AssertFalse emit enum and compat matches legacy const`() {
        val completed = complete(EnumAndBoolHolder::class.java)
        val strDef = defOf(completed, SingleStringEnum::class.java)
        strDef["enum"].assert().isEqualTo(listOf("ONLY"))
        strDef.containsKey("const").assert().isFalse()

        val intDef = defOf(completed, SingleIntEnum::class.java)
        intDef["enum"].assert().isEqualTo(listOf(1))
        intDef.containsKey("const").assert().isFalse()

        val holderProps = defOf(completed, EnumAndBoolHolder::class.java)["properties"] as Map<*, *>
        (holderProps["yes"] as Map<*, *>)["enum"].assert().isEqualTo(listOf(true))
        (holderProps["yes"] as Map<*, *>).containsKey("const").assert().isFalse()
        (holderProps["no"] as Map<*, *>)["enum"].assert().isEqualTo(listOf(false))
        (holderProps["no"] as Map<*, *>).containsKey("const").assert().isFalse()

        val oldDefs = mapOf("s.E" to mapOf("type" to "string", "const" to "ONLY"))
        val newDefs = mapOf("s.E" to mapOf("type" to "string", "enum" to listOf("ONLY")))
        SchemaCompatibility(oldDefs, newDefs).compare("s", "#/\$defs/s.E", "#/\$defs/s.E").assert().isEmpty()
        SchemaCompatibility(newDefs, oldDefs).compare("s", "#/\$defs/s.E", "#/\$defs/s.E").assert().isEmpty()
    }

    @Test
    fun `unwrapped members colliding with owner or another unwrapped member are refused`() {
        listOf(CollidesWithOwner::class.java, CollidesAcrossUnwrapped::class.java).forEach { type ->
            val msg = assertThrows<IllegalStateException> { complete(type) }.message.orEmpty()
            // Jackson 3.2 reaches ObjectWriter's collision guard; Jackson 3.1 refuses the serializer first.
            val refused = ("code" in msg && "collides" in msg) || "no serializer" in msg
            refused.assert().describedAs("${type.simpleName}: $msg").isTrue()
        }
    }

    @Test
    fun `a class reaching itself only through inline JsonTypeInfo positions is refused, while plain recursion builds`() {
        assertThrows<IllegalStateException> { complete(SelfInlineNone::class.java) }
            .message.orEmpty().assert().contains("Cyclic inline @JsonTypeInfo", SelfInlineNone::class.java.name)
        assertThrows<IllegalStateException> { complete(MutualA::class.java) }
            .message.orEmpty().assert().contains(
                "Cyclic inline @JsonTypeInfo",
                MutualA::class.java.name,
                MutualB::class.java.name
            )

        // Positive control: inline @JsonTypeInfo at root of a class whose own recursion is a normal $ref property builds.
        val completed = complete(InlineAtRootOfPlainRecursion::class.java)
        val rootProp = (defOf(completed, InlineAtRootOfPlainRecursion::class.java)["properties"] as Map<*, *>)["root"]
            as Map<*, *>
        (rootProp["properties"] as Map<*, *>).containsKey("kind").assert().isFalse()
        (rootProp["properties"] as Map<*, *>).containsKey("next").assert().isTrue()
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonTypeName("tag")
    data class OwnTag(val label: String)

    data class OwnTagHolder(
        val plain: OwnTag,
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
        val same: OwnTag,
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
        val otherProperty: OwnTag,
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
        val otherInclude: OwnTag,
    )

    /** A class of no type id that turns it off where it holds itself. */
    data class UntaggedNode(
        val id: String,
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
        val next: UntaggedNode? = null,
    )

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    data class TaggedBox<T>(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
        val value: T,
    )

    data class NestedBoxes(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
        val box: TaggedBox<TaggedBox<String>>,
    )

    /** The properties of [type] as the generator alone writes them, its definitions by their classes' names. */
    private fun generated(type: Class<*>): Map<*, *> {
        val inputs = GenerationInputs(WrittenModels(), emptyMap(), emptySet(), LeftOutMembers.EMPTY)
        val schemas = ModelSchemaGenerator(inputs) { null }.generate(mapOf(type.name to type)).schemas
        return propertiesOf(schemas.getValue(type.name))
    }

    private fun propertiesOf(schema: Any?): Map<*, *> = (schema as Map<*, *>)["properties"] as Map<*, *>

    @Test
    fun `a property that says the type id its class says, or none where it has none, refers to the class`() {
        val holder = generated(OwnTagHolder::class.java)
        val tag = Manifest.refSchema(OwnTag::class.java.name)
        holder["plain"].assert().isEqualTo(tag)
        holder["same"].assert().isEqualTo(tag)

        // Another property or another include writes another JSON than the class's definition says.
        val otherProperty = propertiesOf(holder["otherProperty"])
        otherProperty.keys.assert().isEqualTo(setOf("label", "type"))
        (otherProperty["type"] as Map<*, *>)["const"].assert().isEqualTo("tag")
        propertiesOf(holder["otherInclude"]).keys.assert().isEqualTo(setOf("tag"))

        val node = complete(UntaggedNode::class.java)
        val next = (defOf(node, UntaggedNode::class.java)["properties"] as Map<*, *>)["next"]
        next.assert().isEqualTo(
            mapOf(
                "anyOf" to listOf(
                    mapOf("type" to "null"),
                    Manifest.refSchema(SchemaIntrospectorFixtures.keyOf(node, UntaggedNode::class.java)),
                ),
            ),
        )
    }

    @Test
    fun `a generic class within itself at another argument is no cycle of inline positions`() {
        // Each box stands in place without its type id: the outer one's value is the inner one, whose value is text.
        val outer = propertiesOf(generated(NestedBoxes::class.java)["box"])
        outer.keys.assert().isEqualTo(setOf("value"))
        val inner = propertiesOf(outer["value"])
        inner.keys.assert().isEqualTo(setOf("value"))
        inner["value"].assert().isEqualTo(mapOf("type" to "string"))
    }

    @Test
    fun `unions emit x-wow-type-id with default and SubtypeIds reads x-wow-type-id directly`() {
        val completed = complete(UnionHolder::class.java)
        val defaulted = defOf(completed, DefaultedUnion::class.java)
        defaulted[SchemaDialect.TYPE_ID].assert().isEqualTo(mapOf("property" to "kind", "default" to "card"))
        val card = defOf(completed, DefaultedUnion.Card::class.java)
        (card["required"] as List<*>).assert().containsExactly("last4")
        val cash = defOf(completed, DefaultedUnion.Cash::class.java)
        (cash["required"] as List<*>).assert().containsExactly("kind", "note")

        val wrapped = defOf(completed, WrapperObjUnion::class.java)
        wrapped[SchemaDialect.TYPE_ID].assert().isEqualTo(mapOf("wrapper" to "object"))
        (wrapped["anyOf"] as List<*>).assert().hasSize(1)

        // EXISTING_PROPERTY computed discriminator merges const into the subtype and strips readOnly so callers send it.
        val fixed = defOf(completed, ComputedExistingUnion.Fixed::class.java)
        val fixedKind = (fixed["properties"] as Map<*, *>)["kind"] as Map<*, *>
        fixedKind["const"].assert().isEqualTo("fixed")
        fixedKind.containsKey("readOnly").assert().isFalse()
        (fixed["required"] as List<*>).assert().containsExactly("amount", "kind")

        // The one subtype of each is told by its type id, though no other alternative stands beside it.
        SubtypeIds.of(wrapped, completed.defs).map { it.id to it.bodyPath }.assert().containsExactly("only" to ".only")
        val computed = defOf(completed, ComputedExistingUnion::class.java)
        SubtypeIds.of(computed, completed.defs).map { it.id to it.typeIdProperty }
            .assert().containsExactly("fixed" to "kind")
        SubtypeIds.loneSubtypeOf(computed, completed.defs)?.id.assert().isEqualTo("fixed")
        // Its class holds `kind` beside what the property says, which is the one `const` it has.
        SubtypeIds.loneSubtypeOf(fixed, completed.defs)?.id.assert().isEqualTo("fixed")

        // Wrapper array unions emit wrapper=array, and EXISTING_PROPERTY computed $ref enums strip readOnly cleanly.
        val extra = complete(WrapperArrayAndRefEnumHolder::class.java)
        defOf(extra, WrapperArrayUnion::class.java)[SchemaDialect.TYPE_ID]
            .assert().isEqualTo(mapOf("wrapper" to "array"))
        val refFixed = defOf(extra, ComputedRefEnumUnion.Fixed::class.java)
        val refKind = (refFixed["properties"] as Map<*, *>)["kind"] as Map<*, *>
        refKind["const"].assert().isEqualTo("FIXED")
        refKind.containsKey("readOnly").assert().isFalse()
    }

    @Test
    fun `SubtypeIds reads x-wow-type-id directly for property and wrapper unions`() {
        // SubtypeIds trusts x-wow-type-id even when another property also holds distinct const values.
        val ambiguousUnion = mapOf(
            "anyOf" to listOf(
                mapOf(
                    "type" to "object",
                    "properties" to mapOf("a" to mapOf("const" to "x"), "kind" to mapOf("const" to "card")),
                    "required" to listOf("a", "kind"),
                ),
                mapOf(
                    "type" to "object",
                    "properties" to mapOf("a" to mapOf("const" to "y"), "kind" to mapOf("const" to "cash")),
                    "required" to listOf("a", "kind"),
                ),
            ),
            SchemaDialect.TYPE_ID to mapOf("property" to "kind"),
        )
        val subtypes = SubtypeIds.of(ambiguousUnion, emptyMap())
        subtypes.map { it.place }.assert().containsExactly("kind", "kind")
        subtypes.map { it.id }.assert().containsExactly("card", "cash")
        // Without the keyword, which of the two properties holds the type id cannot be told.
        SubtypeIds.of(ambiguousUnion - SchemaDialect.TYPE_ID, emptyMap()).assert().isEmpty()

        // Wrapper object and wrapper array unions use x-wow-type-id directly too.
        val wrapperObjUnion = mapOf(
            "anyOf" to listOf(
                mapOf("type" to "object", "properties" to mapOf("first" to mapOf("type" to "object")), "required" to listOf("first")),
                mapOf("type" to "object", "properties" to mapOf("second" to mapOf("type" to "object")), "required" to listOf("second")),
            ),
            SchemaDialect.TYPE_ID to mapOf("wrapper" to "object"),
        )
        SubtypeIds.of(wrapperObjUnion, emptyMap()).map { it.id to it.bodyPath }
            .assert().containsExactly("first" to ".first", "second" to ".second")
        val wrapperArrayUnion = mapOf(
            "anyOf" to listOf(
                mapOf("type" to "array", "prefixItems" to listOf(mapOf("type" to "string", "const" to "a"), mapOf("type" to "object"))),
                mapOf("type" to "array", "prefixItems" to listOf(mapOf("type" to "string", "const" to "b"), mapOf("type" to "object"))),
            ),
            SchemaDialect.TYPE_ID to mapOf("wrapper" to "array"),
        )
        SubtypeIds.of(wrapperArrayUnion, emptyMap()).map { it.id to it.bodyPath }
            .assert().containsExactly("a" to "[1]", "b" to "[1]")

        // singleValueOf resolves $ref to one-value enums and allOf wrappers without cycling.
        val enumDefs = mapOf(
            "Single" to mapOf("type" to "string", "enum" to listOf("ONLY")),
            "Loop" to mapOf("allOf" to listOf(mapOf("\$ref" to "#/\$defs/Loop"))),
            "Wrapped" to mapOf("allOf" to listOf(mapOf("\$ref" to "#/\$defs/Single"))),
        )
        SubtypeIds.singleValueOf(mapOf("\$ref" to "#/\$defs/Single"), enumDefs).assert().isEqualTo("ONLY")
        SubtypeIds.singleValueOf(mapOf("\$ref" to "#/\$defs/Wrapped"), enumDefs).assert().isEqualTo("ONLY")
        SubtypeIds.singleValueOf(mapOf("\$ref" to "#/\$defs/Loop"), enumDefs).assert().isNull()
    }
}
