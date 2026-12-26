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
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Path

/**
 * A type Wow's JSON writes with a type id (`@JsonTypeInfo`) is described by the classes it writes a value as, each with
 * its discriminator as Jackson writes it, or the build refuses it, naming where it is held and what to declare (#7299).
 */
class SealedTypeSchemasTest {
    /** A sealed class of a CLASS id, one subclass named by `@JsonTypeName`, beside the NAME id of the others. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, property = "@class")
    sealed class Vehicle {
        data class Car(val seats: Int) : Vehicle()

        data class Bike(val gears: Int) : Vehicle()
    }

    /** A sealed class with a sealed subclass: a value is one of the leaves. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    sealed class Animal {
        sealed class Bird : Animal()

        @JsonTypeName("sparrow")
        data class Sparrow(val wingspan: Int) : Bird()

        data class Dog(val name: String) : Animal()
    }

    data class Garage(val vehicle: Vehicle, val animal: Animal, val shape: JavaShape)

    /** An open class of a type id that lists no subtypes: Jackson writes the class of each value. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    open class Payment(val amount: Int)

    data class Ledger(val payments: List<Payment>)

    /** A sealed type with a subclass that is abstract and not sealed. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed class Fee {
        abstract class Custom : Fee()

        data class Flat(val amount: Int) : Fee()
    }

    data class Tariff(val fee: Fee)

    /** A sealed type whose type id names no class a schema can name. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.MINIMAL_CLASS, property = "kind")
    sealed interface Coupon {
        data class Percent(val off: Int) : Coupon
    }

    data class Basket(val coupon: Coupon)

    private fun complete(state: Class<*>, overrides: Map<String, String> = emptyMap()): Manifest =
        SchemaIntrospector(javaClass.classLoader, overrides).complete(stateFragment(state))

    /** The discriminators of the alternatives of [holder]'s property [name], under [property]. */
    private fun discriminators(defs: Map<String, Any?>, holder: Class<*>, name: String, property: String): List<Any?> =
        Polymorphs.alternatives(defs, Polymorphs.property(defs, holder, name)).map { Polymorphs.constOf(it, property) }

    /** The discriminator of [value] under [property], as Wow's JSON writes it as a value of [base]. */
    private fun written(value: Any, base: Class<*>, property: String): String =
        StateJson.mapper.readTree(StateJson.mapper.writerFor(base).writeValueAsString(value))[property].asString()

    @Test
    fun `a sealed type's subclasses should be its alternatives, each discriminated as Wow's JSON writes it`() {
        val defs = complete(Garage::class.java).defs
        discriminators(defs, Garage::class.java, "vehicle", "@class").assert().containsExactlyInAnyOrder(
            written(Vehicle.Car(4), Vehicle::class.java, "@class"),
            written(Vehicle.Bike(21), Vehicle::class.java, "@class"),
        )
        // A sealed subclass is no alternative: a value is one of its leaves, a `@JsonTypeName` its name.
        discriminators(defs, Garage::class.java, "animal", "type").assert().containsExactlyInAnyOrder(
            written(Animal.Sparrow(20), Animal::class.java, "type"),
            written(Animal.Dog("rex"), Animal::class.java, "type"),
        )
        written(Animal.Sparrow(20), Animal::class.java, "type").assert().isEqualTo("sparrow")
    }

    @Test
    fun `a Java sealed type should be described by its permitted subclasses, which Wow's JSON reads back`() {
        val defs = complete(Garage::class.java).defs
        discriminators(defs, Garage::class.java, "shape", "kind").assert().containsExactlyInAnyOrder(
            written(JavaShape.Circle(7), JavaShape::class.java, "kind"),
            written(JavaShape.Square(3), JavaShape::class.java, "kind"),
        )
        // Wow's mapper finds the permitted subclasses: it reads a value back by its written name.
        val json = StateJson.mapper.writerFor(JavaShape::class.java).writeValueAsString(JavaShape.Circle(7))
        StateJson.mapper.readValue(json, JavaShape::class.java).assert().isEqualTo(JavaShape.Circle(7))
    }

    @Test
    fun `a type whose subclasses cannot be known should fail the generation, naming where it is held`() {
        assertThrows<IllegalStateException> { complete(Ledger::class.java) }.message.assert().isEqualTo(
            "Polymorphic types no schema can describe: ${Ledger::class.java.name}.payments[] " +
                "(${Payment::class.java.name}): " +
                "it declares a type id (@JsonTypeInfo) and lists no subtypes of its own, so Jackson writes the class " +
                "of each value, which this build cannot know. Declare the classes a value is written as with @JsonSubTypes, make the " +
                "type a sealed class or interface, or declare its schema in wow { schemaOverrides.put(\"<the class's " +
                "binary name>\", \"<JSON Schema>\") } and give it a reader.",
        )
        assertThrows<IllegalStateException> { complete(Tariff::class.java) }.message.assert().contains(
            "${Tariff::class.java.name}.fee (${Fee::class.java.name}): its subclass ${Fee.Custom::class.java.name} is " +
                "not final and not sealed",
        )
        assertThrows<IllegalStateException> { complete(Basket::class.java) }.message.assert().contains(
            "${Basket::class.java.name}.coupon (${Coupon::class.java.name}): its type id (use = MINIMAL_CLASS, " +
                "include = PROPERTY) is one no schema can name: declare use = NAME or CLASS",
        )
    }

    @Test
    fun `a type whose schema the module declares should not be refused`() {
        val schema = """{"type":"object","properties":{"amount":{"type":"integer","format":"int64"}}}"""
        val defs = complete(Ledger::class.java, mapOf(Payment::class.java.name to schema)).defs
        // The declared schema, with the discriminator the Jackson module gives a class of a type id, as before.
        mapper.writeValueAsString(Polymorphs.property(defs, Ledger::class.java, "payments")).assert()
            .contains("\"amount\":{\"type\":\"integer\",\"format\":\"int64\"}")
        val declared = mapOf("${Ledger::class.java.name}#payments" to """{"type":"array"}""")
        val ledger = SchemaIntrospectorFixtures.defOf(complete(Ledger::class.java, declared), Ledger::class.java)
        (ledger["properties"] as Map<*, *>)["payments"].assert().isEqualTo(mapOf("type" to "array"))
    }

    /** A state of a sealed type, the query module's fixture of a masked read (`sealed-state.defs.json`). */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Figure {
        data class Circle(val radius: Int) : Figure

        data class Square(
            val side: Int,
            @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val label: String,
        ) : Figure
    }

    data class Canvas(val main: Figure, val figures: List<Figure>)

    @Test
    fun `the sealed state's schema should be the snapshot the query module reads`() {
        val defs = complete(Canvas::class.java).defs
        val snapshot = Path.of("src", "test", "resources", "query-keywords", "sealed-state.defs.json")
        if (System.getProperty("wow-test.snapshot.update").equals("true", ignoreCase = true)) {
            snapshot.toFile().writeText(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(defs) + "\n")
        }
        defs.assert().isEqualTo(mapper.readValue(snapshot.toFile(), Map::class.java))
    }

    private val mapper = jacksonObjectMapper()
}
