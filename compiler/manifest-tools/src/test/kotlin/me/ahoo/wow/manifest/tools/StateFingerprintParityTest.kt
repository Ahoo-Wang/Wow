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

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.PolymorphicTypes
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The state's fingerprint and its schema each find out themselves what a polymorphic value is written as: the first
 * asks Jackson ([StateJson.shape]), the second reads the annotations ([PolymorphicTypes]). They tell the same type ids,
 * in the same property (#10489).
 */
class StateFingerprintParityTest {
    /** The property [name] of [state] is declared as [type], whose type id is the property [typeId]. */
    private class Row(
        val state: Class<*>,
        val name: String,
        val type: Class<*>,
        val typeId: String,
        val shape: String = StateJson.shape(type),
    )

    private val rows = listOf(
        // Sealed types: a CLASS id, a sealed class between, a Java type, an inherited id, one subclass alone.
        Row(SealedTypeSchemasTest.Garage::class.java, "vehicle", SealedTypeSchemasTest.Vehicle::class.java, "@class"),
        Row(SealedTypeSchemasTest.Garage::class.java, "animal", SealedTypeSchemasTest.Animal::class.java, "type"),
        Row(SealedTypeSchemasTest.Garage::class.java, "shape", JavaShape::class.java, "kind"),
        Row(InheritedTypeIdsTest.Plan::class.java, "shape", InheritedTypeIdsTest.Shape::class.java, "kind"),
        Row(InheritedTypeIdsTest.Plan::class.java, "round", InheritedTypeIdsTest.Shape.Round::class.java, "kind"),
        Row(InheritedTypeIdsTest.Plan::class.java, "token", InheritedTypeIdsTest.Token::class.java, "kind"),
        Row(PolymorphicTypesTest.Holder::class.java, "single", PolymorphicTypesTest.Single::class.java, "kind"),
        // Listed types that list themselves: names from the list, from the class, and from nothing.
        self(
            PolymorphicEdgeSchemasTest.SelfPayState::class.java,
            "payments",
            PolymorphicEdgeSchemasTest.SelfPay::class.java,
        ),
        self(
            PolymorphicEdgeSchemasTest.ExistingSelfPayState::class.java,
            "payment",
            PolymorphicEdgeSchemasTest.ExistingSelfPay::class.java,
        ),
        self(
            PolymorphicEdgeSchemasTest.TypeNamedSelfState::class.java,
            "payment",
            PolymorphicEdgeSchemasTest.TypeNamedSelf::class.java,
        ),
        self(
            PolymorphicEdgeSchemasTest.UnnamedSelfState::class.java,
            "payment",
            PolymorphicEdgeSchemasTest.UnnamedSelf::class.java,
        ),
        self(
            PolymorphicEdgeSchemasTest.DefaultImplSelfState::class.java,
            "payment",
            PolymorphicEdgeSchemasTest.DefaultImplSelf::class.java,
        ),
        // A value class: only as a property holds it is the value within written with its type id.
        Row(
            VsMediumHolderProperty::class.java,
            "v",
            VsMediumHolder::class.java,
            "kind",
            StateJson.shape(VsMediumHolderProperty::class.java).substringAfter(",v:").removeSuffix("}"),
        ),
    )

    private fun self(state: Class<*>, name: String, type: Class<*>) = Row(state, name, type, "kind")

    @Test
    fun `a polymorphic value's type ids are the discriminators of its schema`() = rows.forEach { row ->
        val written = Shape.of(row.shape)
        written.typeId.assert().describedAs(row.type.name).isEqualTo(row.typeId)
        written.ids.assert().describedAs(row.type.name).isNotEmpty()
            .containsExactlyInAnyOrderElementsOf(discriminators(row.state, row.name, row.typeId))
    }

    /** Jackson also finds the subclass this sealed type does not list. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(Partial.Listed::class, name = "listed"))
    sealed interface Partial {
        data class Listed(val x: Int) : Partial

        @JsonTypeName("left-out")
        data class LeftOut(val y: Int) : Partial
    }

    /** What an unknown id is read as, which nothing lists. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind", defaultImpl = Unknown::class)
    @JsonSubTypes(JsonSubTypes.Type(Known::class, name = "known"))
    interface Defaulted
    data class Known(val x: Int) : Defaulted

    @JsonTypeName("unknown")
    data class Unknown(val raw: String) : Defaulted

    data class HoldsPartial(val partial: Partial)
    data class HoldsDefaulted(val defaulted: Defaulted)

    @Test
    fun `a sealed type that lists some of its subclasses has the ids of all, and the build refuses it`() {
        Shape.of(StateJson.shape(Partial::class.java)).ids.assert().containsExactly("left-out", "listed")
        assertThrows<IllegalStateException> { discriminators(HoldsPartial::class.java, "partial", "kind") }
            .message.assert().contains("${Partial::class.java.name}): polymorphic union has 2 subtypes")
    }

    /** A snapshot may hold it, since it is written and read back as any other. */
    @Test
    fun `the fingerprint also tells a default that nothing lists, which the schema leaves out`() {
        Shape.of(StateJson.shape(Defaulted::class.java)).ids.assert().containsExactly("known", "unknown")
        discriminators(HoldsDefaulted::class.java, "defaulted", "kind").assert().containsExactly("known")
    }

    private fun discriminators(state: Class<*>, name: String, typeId: String): List<String> {
        val defs = SchemaIntrospector(javaClass.classLoader).complete(stateFragment(state)).defs
        return Polymorphs.alternatives(defs, Polymorphs.property(defs, state, name))
            .map { Polymorphs.constOf(it, typeId) as String }
    }

    /** What the shape of a polymorphic type says: the property of its type id, and each alternative's [ids]. */
    private class Shape(val typeId: String, val ids: List<String>) {
        companion object {
            private val POLYMORPHIC = Regex("""oneOf\((?:EXISTING_)?PROPERTY ([^;]+);(.*)\)""")

            fun of(shape: String): Shape {
                val (typeId, alternatives) = checkNotNull(POLYMORPHIC.matchEntire(shape)) { shape }.destructured
                return Shape(typeId, split(alternatives).map { it.substringBefore(':').removePrefix("*") })
            }

            /** [alternatives] at the commas that no bracket holds. */
            private fun split(alternatives: String): List<String> {
                var depth = 0
                val parts = mutableListOf(StringBuilder())
                alternatives.forEach {
                    if (it in "({<") depth++
                    if (it in ")}>") depth--
                    if (it == ',' && depth == 0) parts += StringBuilder() else parts.last().append(it)
                }
                return parts.map { it.toString() }
            }
        }
    }
}
