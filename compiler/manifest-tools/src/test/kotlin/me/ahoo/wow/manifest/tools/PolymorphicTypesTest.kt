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
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.WrittenPlaces
import me.ahoo.wow.manifest.tools.schema.PolymorphicTypes
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.annotation.JsonAppend

/** Which classes [PolymorphicTypes] takes a value of a type of a type id for, and what it refuses (#7299). */
class PolymorphicTypesTest {
    /** A sealed type whose type id is none: Jackson writes it as its subclass's bean, no polymorphism. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
    sealed interface Untyped {
        data class Only(val x: Int) : Untyped
    }

    /** A sealed type of one subclass. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Single {
        data class Only(val x: Int) : Single
    }

    /** A sealed type of a type id written beside the value, which no schema can name. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXTERNAL_PROPERTY, property = "kind")
    sealed interface External {
        data class Only(val x: Int) : External
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(Listed.Only::class, name = "only"))
    sealed interface Listed {
        data class Only(val x: Int) : Listed
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    open class Open

    /** A sealed type with a subinterface that is not sealed: what implements it cannot be known. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Branching {
        interface Open : Branching

        data class Closed(val x: Int) : Branching
    }

    /** A sealed class with an open subclass, which a class elsewhere may extend. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed class Opening {
        open class Ajar : Opening()

        data class Shut(val x: Int) : Opening()
    }

    data class Holder(val single: Single)

    @Test
    fun `a sealed type's alternatives should be its leaves, and none for a type of no type id, of listed subtypes or refused`() {
        PolymorphicTypes.sealedAlternatives(Single::class.java).assert().containsExactly(Single.Only::class.java)
        PolymorphicTypes.sealedAlternatives(Untyped::class.java).assert().isNull()
        PolymorphicTypes.sealedAlternatives(Listed::class.java).assert().isNull()
        PolymorphicTypes.sealedAlternatives(Open::class.java).assert().isNull()
        PolymorphicTypes.sealedAlternatives(External::class.java).assert().isNull()
        PolymorphicTypes.problemOf(Untyped::class.java).assert().isNull()
        PolymorphicTypes.problemOf(Listed::class.java).assert().isNull()
        PolymorphicTypes.problemOf(Branching::class.java).assert().isEqualTo(
            "its subclass ${Branching.Open::class.java.name} is not final and not sealed, so the classes its values " +
                "are written as cannot be known",
        )
        PolymorphicTypes.problemOf(Opening::class.java).assert().isEqualTo(
            "its subclass ${Opening.Ajar::class.java.name} is not final and not sealed, so the classes its values " +
                "are written as cannot be known",
        )
        PolymorphicTypes.problemOf(External::class.java).assert()
            .isEqualTo(
                "its type id (use = NAME, include = EXTERNAL_PROPERTY) is one no schema can name: declare use = NAME " +
                    "or CLASS",
            )
    }

    @Test
    fun `a sealed type of one subclass should be a one-element anyOf with x-wow-type-id`() {
        val defs = SchemaIntrospector(javaClass.classLoader).complete(stateFragment(Holder::class.java)).defs
        val single = Polymorphs.property(defs, Holder::class.java, "single")
        (single["anyOf"] as List<*>).size.assert().isEqualTo(1)
        single["x-wow-type-id"].assert().isEqualTo(mapOf("property" to "kind"))
        Polymorphs.alternatives(defs, single).map { Polymorphs.constOf(it, "kind") }.assert()
            .containsExactly("PolymorphicTypesTest\$Single\$Only")
    }

    /**
     * A type of a type id no schema can name that lists its subtypes, each of which declares a named type id of its
     * own (#7524): Jackson writes a value through the type's id, `{"@c":".OwnIdCard"}`, not the subtype's, so a
     * schema read from the subtypes would state `"OwnIdCard"`, a value no writer writes.
     */
    @JsonTypeInfo(use = JsonTypeInfo.Id.MINIMAL_CLASS, property = "@c")
    @JsonSubTypes(JsonSubTypes.Type(OwnIdCard::class), JsonSubTypes.Type(OwnIdWallet::class))
    interface OwnIdPayment

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "@c")
    data class OwnIdCard(val number: String) : OwnIdPayment

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "@c")
    data class OwnIdWallet(val id: String) : OwnIdPayment

    data class OwnIdHolder(val payment: OwnIdPayment)

    @Test
    fun `a type that lists its subtypes should still be refused a type id no schema can name`() {
        val unnamed = "its type id (use = MINIMAL_CLASS, include = PROPERTY) is one no schema can name: declare use = " +
            "NAME or CLASS"
        PolymorphicTypes.problemOf(OwnIdPayment::class.java).assert().isEqualTo(unnamed)
        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader).complete(stateFragment(OwnIdHolder::class.java))
        }.message.assert()
            .contains("${OwnIdHolder::class.java.name}.payment (${OwnIdPayment::class.java.name}): $unnamed")
        // A listed type of a type id a schema names is generated, as before.
        PolymorphicTypes.problemOf(Listed::class.java).assert().isNull()
    }

    /** A type of no type id of its own whose subtypes each declare a named one. */
    interface PlainPayment

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "@c")
    data class PlainCard(val number: String) : PlainPayment

    /** A property that declares a type id no schema can name, and lists the subtypes: Jackson writes the property's. */
    data class OwnIdProperty(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.MINIMAL_CLASS, property = "@c")
        @field:JsonSubTypes(JsonSubTypes.Type(PlainCard::class))
        val payment: PlainPayment,
    )

    @Test
    fun `a property that lists its subtypes should still be refused a type id no schema can name`() {
        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader).complete(stateFragment(OwnIdProperty::class.java))
        }.message.assert().contains(
            "${OwnIdProperty::class.java.name}.payment (${PlainPayment::class.java.name}): its type id " +
                "(use = MINIMAL_CLASS, include = PROPERTY) is one no schema can name",
        )
    }

    /** A class a writer appends an attribute to: Jackson's virtual property, which no member of the class declares. */
    @JsonAppend(attrs = [JsonAppend.Attr(value = "appended")])
    data class Appended(val sku: String)

    @Test
    fun `each property a walk meets should be named by the class that declares it`() {
        val steps = mutableListOf<WrittenPlaces.Step>()
        WrittenPlaces(WrittenModels()) { step ->
            steps += step
            false
        }.walk(Appended::class.java)
        steps.map { it.path to it.property }.assert().contains(
            "${Appended::class.java.name}.sku" to "${Appended::class.java.name}#sku",
        )
        steps.first().property.assert().isNull()
    }
}
