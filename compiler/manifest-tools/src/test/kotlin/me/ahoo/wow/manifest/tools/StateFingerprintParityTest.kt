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

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Payment {
        @JsonTypeName("card")
        data class Card(val number: String) : Payment

        @JsonTypeName("cash")
        data class Cash(val amount: Int) : Payment
    }

    @JvmInline
    value class Tender(val payment: Payment)

    @JvmInline
    value class Payments(val all: List<Payment>) : List<Payment> by all

    class Boxed(val payment: Payment, val tenders: List<Tender>, val lists: List<Payments>)

    /** What a container boxes (#11157): the build asks for the schema of a [Tender], and derives that of [Payments]. */
    @Test
    fun `a value class in a list has the type ids of what it holds in both`() {
        val payment = "\"\$ref\":\"#/\$defs/${Payment::class.java.name}\""
        val manifest = SchemaIntrospector(
            javaClass.classLoader,
            schemaOverrides = mapOf(Tender::class.java.name to "{$payment}"),
        ).complete(stateFragment(Boxed::class.java))
        val ids = Polymorphs.alternatives(
            manifest.defs,
            Polymorphs.property(manifest.defs, Boxed::class.java, "payment")
        )
            .map { Polymorphs.constOf(it, "kind") as String }
        val properties = SchemaIntrospectorFixtures.defOf(manifest, Boxed::class.java)["properties"] as Map<*, *>
        val list = (properties["lists"] as Map<*, *>)["items"] as Map<*, *>
        listOf(
            Polymorphs.property(manifest.defs, Boxed::class.java, "tenders"),
            Polymorphs.resolved(manifest.defs, list["items"] as Map<*, *>),
        ).forEach { held ->
            Polymorphs.alternatives(manifest.defs, held).map { Polymorphs.constOf(it, "kind") }.assert().isEqualTo(ids)
        }

        // Each on its own, since one met again is a number.
        class TendersAlone(val held: List<Tender>)
        class ListsAlone(val held: List<Payments>)
        listOf(
            StateJson.shape(TendersAlone::class.java).removeSurrounding("{held:java.util.List<", ">}"),
            StateJson.shape(ListsAlone::class.java).removeSurrounding("{held:java.util.List<java.util.List<", ">>}"),
        ).forEach { shape ->
            Shape.of(shape).typeId.assert().isEqualTo("kind")
            Shape.of(shape).ids.assert().containsExactlyInAnyOrderElementsOf(ids)
        }
        // And the Manifest carries the fingerprint that a snapshot does.
        manifest.contexts.single().aggregates.single().state.fingerprint.assert()
            .isEqualTo(StateJson.fingerprint(Boxed::class.java))
    }

    class PaymentList : ArrayList<Payment>()
    class HoldsPaymentList(val payments: PaymentList)

    /** A parameterless container subclass (#11050) reports the same polymorphic element type ids in both. */
    @Test
    fun `a parameterless list subclass over a polymorphic element agrees in both`() {
        val manifest = SchemaIntrospector(javaClass.classLoader).complete(stateFragment(HoldsPaymentList::class.java))
        val ids = discriminators(HoldsPaymentList::class.java, "payments", "kind")
        val shape = StateJson.shape(HoldsPaymentList::class.java)
            .removeSurrounding("{payments:${PaymentList::class.java.name}<", ">}")
        Shape.of(shape).typeId.assert().isEqualTo("kind")
        Shape.of(shape).ids.assert().containsExactlyInAnyOrderElementsOf(ids)
        manifest.contexts.single().aggregates.single().state.fingerprint.assert()
            .isEqualTo(StateJson.fingerprint(HoldsPaymentList::class.java))
    }

    /** A concrete subtype held as itself (#11249) carries the same discriminator in its fingerprint and schema. */
    @Test
    fun `a concrete subtype held as itself agrees in both`() {
        val manifest = SchemaIntrospector(javaClass.classLoader)
            .complete(stateFragment(InheritedTypeIdsTest.Plan::class.java))
        val circle = Polymorphs.property(manifest.defs, InheritedTypeIdsTest.Plan::class.java, "circle")
        val expectedId = Polymorphs.constOf(circle, "kind") as String
        val written = Shape.of(StateJson.shape(InheritedTypeIdsTest.Shape.Round.Circle::class.java))
        written.typeId.assert().isEqualTo("kind")
        written.ids.assert().containsExactly(expectedId)
        manifest.contexts.single().aggregates.single().state.fingerprint.assert()
            .isEqualTo(StateJson.fingerprint(InheritedTypeIdsTest.Plan::class.java))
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
            .message.assert().contains(
                Partial.LeftOut::class.java.name,
                "union subtype is written by Jackson but missing from schema alternatives",
            )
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
