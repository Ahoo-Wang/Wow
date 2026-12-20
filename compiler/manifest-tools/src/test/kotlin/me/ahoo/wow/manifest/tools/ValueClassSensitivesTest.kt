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

import com.fasterxml.jackson.annotation.JsonValue
import io.swagger.v3.oas.annotations.media.Schema
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.Mask
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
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
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Path
import java.util.Optional

/**
 * The shapes in which Kotlin's value classes and type parameters hid a `@Sensitive` value from the generator, which
 * left it unmarked, so answered and published raw (#7503): each is marked as the plain property is. The KSP side
 * (`AccessResolver`, `AccessTest`) holds these declarations sensitive too: a value class carrying `@Sensitive` on
 * itself or on its property, and a property inheriting it from the getter it overrides. Nothing here checks that the
 * two sides agree on every shape (#7554).
 */
class ValueClassSensitivesTest {
    /** A value class that is not sensitive itself: its getter's name is mangled (`getPhone-<hash>`). */
    @JvmInline
    value class Phone(val value: String)

    data class GetterPhones(
        @get:Sensitive(SensitivityLevel.CONFIDENTIAL) val getter: Phone,
        @field:Sensitive(SensitivityLevel.DISPLAY, mask = Mask(keepPrefix = 3, keepSuffix = 4)) val field: Phone,
        @get:Schema(description = "The phone, by the getter.") val described: Phone,
    )

    interface PhoneModel {
        @get:Sensitive(SensitivityLevel.CONFIDENTIAL)
        val phone: Phone
    }

    data class ModelState(override val phone: Phone, val name: String) : PhoneModel

    abstract class PhoneBase {
        @get:Sensitive(SensitivityLevel.DISPLAY)
        abstract val phone: Phone
    }

    data class BaseState(override val phone: Phone) : PhoneBase()

    /** Sensitive by the property of the value class, on its getter or on its field. */
    @JvmInline
    value class Card(@get:Sensitive(SensitivityLevel.CONFIDENTIAL) val value: String)

    @JvmInline
    value class FieldCard(@field:Sensitive(SensitivityLevel.DISPLAY) val value: String)

    @JvmInline
    @Sensitive(SensitivityLevel.CONFIDENTIAL)
    value class Code(val value: String)

    /** Sensitive by the value class it wraps. */
    @JvmInline
    value class WrappedCode(val code: Code)

    /** Sensitive by the member Jackson writes it by. */
    data class Iban(@JsonValue @get:Sensitive(SensitivityLevel.CONFIDENTIAL) val value: String)

    data class Cards(val card: Card, val fieldCard: FieldCard, val wrapped: WrappedCode, val iban: Iban)

    data class Box<T>(val items: List<T>, val one: T)

    /** `Box<Code>` used twice, so its definition is not inlined; and a `Box` of a nullable `Code`. */
    data class Boxes(
        val box: Box<Code>,
        val other: Box<Code>,
        val nullable: Box<Code?>,
        val sequence: Sequence<Code>,
        val maybe: Optional<Code>,
    )

    /** Sensitive by the getter Jackson writes it by; and a Java type sensitive by its `@JsonValue` field. */
    data class Token(@get:JsonValue @get:Sensitive(SensitivityLevel.CONFIDENTIAL) val text: String) {
        /** A property beside the one Jackson writes the type by. */
        val length: Int get() = text.length
    }

    data class Tokens(val token: Token, val code: JavaCode)

    @JvmInline
    value class Twice(
        @get:Sensitive(SensitivityLevel.DISPLAY)
        @field:Sensitive(SensitivityLevel.CONFIDENTIAL)
        val value: String,
    )

    data class TwiceState(val value: Twice)

    @JvmInline
    @Sensitive(SensitivityLevel.DISPLAY)
    value class Disagreeing(@get:Sensitive(SensitivityLevel.CONFIDENTIAL) val value: String)

    data class DisagreeingState(val value: Disagreeing)

    @JvmInline
    @Sensitive(SensitivityLevel.DISPLAY)
    value class Repeated(@get:Sensitive(SensitivityLevel.DISPLAY) val value: String)

    data class RepeatedState(val value: Repeated)

    /** A value class written as a list of a sensitive one. */
    @JvmInline
    value class Codes(val items: List<Code>)

    interface HasNumber {
        @get:Sensitive(SensitivityLevel.CONFIDENTIAL)
        val number: String
    }

    /** Sensitive by the interface getter its property overrides. */
    @JvmInline
    value class NumberCard(override val number: String) : HasNumber

    interface Model<T> {
        val phone: T
    }

    /** An override of a generic member, sensitive by its own getter. */
    data class GenericPhone(@get:Sensitive(SensitivityLevel.DISPLAY) override val phone: Phone) : Model<Phone>

    /** A bean that implements `Iterable`: Jackson writes it by its property, which alone is marked. */
    class PhoneBook(val entries: List<Code>) : Iterable<Code> by entries

    /** A sensitive value in the containers and declarations a value type reaches beyond a property of its own type. */
    data class Containers(
        val codes: Codes,
        val byName: Map<String, Code>,
        val nested: List<List<Code>>,
        val numberCard: NumberCard,
        val generic: GenericPhone,
        val book: PhoneBook,
        val java: JavaIbans,
        val token: Token,
    )

    /** Every shape above in one state, whose `$defs` and sample the query module masks (`value-class-sensitives.*`). */
    data class ValueClassShapes(
        val getters: GetterPhones,
        val model: ModelState,
        val base: BaseState,
        val cards: Cards,
        val boxes: Boxes,
        val containers: Containers,
    )

    private val mapper = jacksonObjectMapper()

    /** The classes Jackson writes as their text, which introspection cannot see: their schemas are declared. */
    private val overrides = listOf(
        Code::class.java,
        Iban::class.java,
        JavaIban::class.java,
        Token::class.java,
        JavaCode::class.java,
    ).associate { it.name to """{"type":"string"}""" }

    private fun complete(fragment: Manifest): Manifest = SchemaIntrospector(javaClass.classLoader, overrides)
        .complete(fragment)

    @Suppress("UNCHECKED_CAST")
    private fun propertiesOf(defs: Map<String, Any?>, type: String): Map<String, Map<String, Any?>> =
        SchemaIntrospectorFixtures.defOf(Manifest(defs = defs), type)["properties"] as Map<String, Map<String, Any?>>

    private fun propertiesOf(type: Class<*>): Map<String, Map<String, Any?>> =
        propertiesOf(complete(stateFragment(type)).defs, type.name)

    private fun level(level: String) = mapOf("level" to level)

    @Test
    fun `a getter's sensitivity should mark a property of a value class's type, as a field's does`() {
        val properties = propertiesOf(GetterPhones::class.java)
        properties["getter"]!!["x-wow-sensitive"].assert().isEqualTo(level("confidential"))
        properties["getter"]!!["x-wow-mask"].assert().isEqualTo(mapOf("keepPrefix" to 0, "keepSuffix" to 0))
        properties["field"]!!["x-wow-sensitive"].assert().isEqualTo(level("display"))
        properties["described"]!!["description"].assert().isEqualTo("The phone, by the getter.")
    }

    @Test
    fun `a sensitivity inherited from an overridden getter should mark a property of a value class's type`() {
        propertiesOf(ModelState::class.java)["phone"]!!["x-wow-sensitive"].assert().isEqualTo(level("confidential"))
        propertiesOf(BaseState::class.java)["phone"]!!["x-wow-sensitive"].assert().isEqualTo(level("display"))
    }

    @Test
    fun `a value class should be sensitive by its property, by the one it wraps, and a type by its JSON value`() {
        val properties = propertiesOf(Cards::class.java)
        properties["card"]!!["x-wow-sensitive"].assert().isEqualTo(level("confidential"))
        properties["fieldCard"]!!["x-wow-sensitive"].assert().isEqualTo(level("display"))
        properties["wrapped"]!!["x-wow-sensitive"].assert().isEqualTo(level("confidential"))
        properties["iban"]!!["x-wow-sensitive"].assert().isEqualTo(level("confidential"))
    }

    @Test
    fun `a sensitive value type should mark the properties that hold it through a type parameter or any container`() {
        val defs = complete(stateFragment(Boxes::class.java)).defs
        val box = propertiesOf(defs, "${Box::class.java.name}(${Code::class.java.name})")
        box["items"]!!["x-wow-sensitive"].assert().isEqualTo(level("confidential"))
        box["one"]!!["x-wow-sensitive"].assert().isEqualTo(level("confidential"))
        val nullable = propertiesOf(defs, Boxes::class.java.name)["nullable"]!!["properties"] as Map<*, *>
        (nullable["items"] as Map<*, *>)["x-wow-sensitive"].assert().isEqualTo(level("confidential"))
        (nullable["one"] as Map<*, *>)["x-wow-sensitive"].assert().isEqualTo(level("confidential"))
        val boxes = propertiesOf(defs, Boxes::class.java.name)
        boxes["sequence"]!!["x-wow-sensitive"].assert().isEqualTo(level("confidential"))
        boxes["maybe"]!!["x-wow-sensitive"].assert().isEqualTo(level("confidential"))
    }

    @Test
    fun `a type should be sensitive by the getter or the Java field Jackson writes it by`() {
        val properties = propertiesOf(Tokens::class.java)
        properties["token"]!!["x-wow-sensitive"].assert().isEqualTo(level("confidential"))
        properties["code"]!!["x-wow-sensitive"].assert().isEqualTo(level("display"))
    }

    @Test
    fun `a value class's property that declares several sensitivities should fail the generation`() {
        assertThrows<IllegalStateException> { complete(stateFragment(TwiceState::class.java)) }.message.assert()
            .contains("${Twice::class.java.name}.value declares several @Sensitive.")
    }

    @Test
    fun `a Java field should be sensitive by the value type its JVM generics hold`() {
        val properties = propertiesOf(JavaIbans::class.java)
        listOf("list", "array", "byName", "maybe").forEach { name ->
            properties[name]!!["x-wow-sensitive"].assert().describedAs(name).isEqualTo(level("confidential"))
        }
    }

    @Test
    fun `a value class and its property that declare different sensitivities should fail the generation`() {
        assertThrows<IllegalStateException> { complete(stateFragment(DisagreeingState::class.java)) }.message.assert()
            .contains(Disagreeing::class.java.name, "${Disagreeing::class.java.name}.value", "DISPLAY", "CONFIDENTIAL")
        propertiesOf(RepeatedState::class.java)["value"]!!["x-wow-sensitive"].assert().isEqualTo(level("display"))
    }

    @Test
    fun `the shapes' defs and a state of them should be the snapshots the query module masks`() {
        val defs = complete(stateFragment(ValueClassShapes::class.java)).defs
        assertSnapshot(defs, "value-class-sensitives.defs.json")
        val sample = StateJson.mapper.readValue(StateJson.mapper.writeValueAsString(SAMPLE), Map::class.java)
        assertSnapshot(mapOf("shop.plan" to sample), "value-class-sensitives.samples.json")
    }

    /** [value], or the snapshot of [name] rewritten from it when the build asks (`-Dwow-test.snapshot.update=true`). */
    private fun assertSnapshot(value: Map<String, Any?>, name: String) {
        val snapshot = Path.of("src", "test", "resources", "query-keywords", name)
        if (System.getProperty("wow-test.snapshot.update").equals("true", ignoreCase = true)) {
            snapshot.toFile().writeText(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(value) + "\n")
        }
        value.assert().isEqualTo(mapper.readValue(snapshot.toFile(), Map::class.java))
    }

    @Test
    fun `an event and a command of these shapes should be marked as a state is`() {
        val held = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            "plan",
                            state = StateManifest(schemaRef(BaseState::class.java.name)),
                            commands = listOf(CommandManifest("Set", schema = schemaRef(Cards::class.java.name))),
                            events = listOf(
                                EventManifest("Changed", schema = schemaRef(GetterPhones::class.java.name)),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val defs = complete(held).defs
        propertiesOf(defs, Cards::class.java.name)["card"]!!["x-wow-sensitive"].assert()
            .isEqualTo(level("confidential"))
        propertiesOf(defs, GetterPhones::class.java.name)["getter"]!!["x-wow-sensitive"].assert()
            .isEqualTo(level("confidential"))
    }

    private companion object {
        /** Each sensitive value its own text, a CONFIDENTIAL one `c-…`, a DISPLAY one `d-…`; the others plain. */
        val SAMPLE = ValueClassShapes(
            getters = GetterPhones(Phone("c-getter"), Phone("d-13812345678"), Phone("plain-described")),
            model = ModelState(Phone("c-model"), "plain-name"),
            base = BaseState(Phone("d-base")),
            cards = Cards(
                card = Card("c-card"),
                fieldCard = FieldCard("d-field-card"),
                wrapped = WrappedCode(Code("c-wrapped")),
                iban = Iban("c-iban"),
            ),
            boxes = Boxes(
                box = Box(listOf(Code("c-item")), Code("c-one")),
                other = Box(emptyList(), Code("c-other")),
                nullable = Box(listOf(Code("c-nullable-item"), null), null),
                sequence = sequenceOf(Code("c-sequence")),
                maybe = Optional.of(Code("c-maybe")),
            ),
            containers = Containers(
                codes = Codes(listOf(Code("c-codes"))),
                byName = mapOf("k" to Code("c-by-name")),
                nested = listOf(listOf(Code("c-nested"))),
                numberCard = NumberCard("c-number-card"),
                generic = GenericPhone(Phone("d-generic")),
                book = PhoneBook(listOf(Code("c-book"))),
                java = JavaIbans().apply {
                    list = listOf(JavaIban("c-java-list"))
                    array = arrayOf(JavaIban("c-java-array"))
                    byName = mapOf("k" to JavaIban("c-java-map"))
                    maybe = Optional.of(JavaIban("c-java-maybe"))
                },
                token = Token("c-token"),
            ),
        )
    }
}
