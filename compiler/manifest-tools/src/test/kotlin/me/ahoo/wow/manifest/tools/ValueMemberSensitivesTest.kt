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
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.QueryText
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.model.ValueMember
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Where a value type's sensitivity is declared beyond its class and its own member, each as Jackson reads it: an
 * annotation class carrying `@Sensitive`, a getter the member overrides, an interface's `@JsonValue` getter, a
 * property overriding a generic supertype's member; and the declarations no read could honour, refused by name: a
 * `@Sensitive` member the type is not written by, a generic value class holding a sensitive type through its type
 * parameter, `@QueryText` on maps reached through generics.
 */
class ValueMemberSensitivesTest {
    @Sensitive(SensitivityLevel.CONFIDENTIAL)
    @Target(AnnotationTarget.CLASS, AnnotationTarget.FIELD, AnnotationTarget.PROPERTY_GETTER)
    @Retention(AnnotationRetention.RUNTIME)
    annotation class Secret

    @JvmInline
    @Secret
    value class Token(val value: String)

    data class Tokens(val token: Token)

    @Secret
    class PlainSecret(val text: String)

    data class PlainSecrets(val plain: PlainSecret)

    interface HasNumber {
        @get:Sensitive(SensitivityLevel.CONFIDENTIAL)
        val number: String
    }

    @JvmInline
    value class NumberCard(override val number: String) : HasNumber

    @JvmInline
    value class LooserNumberCard(@get:Sensitive(SensitivityLevel.DISPLAY) override val number: String) : HasNumber

    data class NumberCards(val card: NumberCard)

    data class LooserNumberCards(val card: LooserNumberCard)

    interface Valued {
        @get:JsonValue
        @get:Sensitive(SensitivityLevel.CONFIDENTIAL)
        val value: String
    }

    data class ValuedIban(override val value: String) : Valued

    data class ValuedIbans(val iban: ValuedIban)

    /** An interface whose `@JsonValue` getter has a body: a class implementing it declares no getter of its own. */
    interface DefaultValued {
        @get:JsonValue
        @get:Sensitive(SensitivityLevel.CONFIDENTIAL)
        val value: String
            get() = "c-default"
    }

    class DefaultIban : DefaultValued {
        companion object {
            @JvmStatic
            @com.fasterxml.jackson.annotation.JsonCreator
            fun of(ignored: String): DefaultIban = DefaultIban()
        }
    }

    data class DefaultIbans(val iban: DefaultIban)

    /** A value class whose property has no getter: sensitive by its class. */
    @JvmInline
    @Sensitive(SensitivityLevel.DISPLAY)
    value class PrivateCode(private val raw: String)

    data class PrivateCodes(val code: PrivateCode)

    /** A value class with a computed property beside the one it wraps: written by the one it wraps. */
    @JvmInline
    value class Labelled(@get:Sensitive(SensitivityLevel.CONFIDENTIAL) val text: String) {
        val abbreviation: String get() = text.take(1)
    }

    data class LabelledTexts(val label: Labelled)

    @JvmInline
    value class Phone(val value: String)

    interface Model<T> {
        val phone: T
    }

    data class ModelPhone(@get:Sensitive(SensitivityLevel.CONFIDENTIAL) override val phone: Phone) : Model<Phone>

    abstract class Base<T> {
        abstract val phone: T
    }

    data class BasePhone(@get:Sensitive(SensitivityLevel.DISPLAY) override val phone: Phone) : Base<Phone>()

    interface SensitiveModel<T> {
        @get:Sensitive(SensitivityLevel.CONFIDENTIAL)
        val phone: T
    }

    data class InheritedPhone(override val phone: Phone) : SensitiveModel<Phone>

    /** A superclass's private property of the same name, which a property does not override. */
    abstract class PrivateBase {
        // Declared only to be found by its name and not taken as overridden.
        @Suppress("UnusedPrivateProperty")
        @get:Sensitive(SensitivityLevel.CONFIDENTIAL)
        private val phone: String
            get() = ""
    }

    data class PublicPhone(val phone: Phone) : PrivateBase()

    class StrayIban(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) private val raw: String) {
        @JsonValue
        fun text(): String = raw
    }

    data class StrayIbans(val iban: StrayIban)

    data class JavaStrayIbans(val iban: JavaStrayIban)

    class MetaStrayIban(@field:Secret private val raw: String) {
        @JsonValue
        fun text(): String = raw
    }

    data class MetaStrayIbans(val iban: MetaStrayIban)

    @JvmInline
    @Sensitive(SensitivityLevel.CONFIDENTIAL)
    value class Code(val value: String)

    @JvmInline
    value class Wrapper<T>(val value: T)

    /** Only written: a property that is read is refused for the argument the JVM does not keep (#11049). */
    class WrappedCodes {
        val code: Wrapper<Code> get() = Wrapper(Code("c"))
    }

    /** A value class whose type parameter types nothing it writes: a phantom type. */
    @JvmInline
    value class Tagged<T>(val raw: String)

    data class WrappedTexts(
        val text: Wrapper<String>,
        val any: Wrapper<*>,
        val anything: Map<String, *>,
        val tagged: Tagged<Code>,
    )

    data class JavaHeldCodes(val code: JavaHolders.Holder<Code>)

    data class JavaPhantomCodes(val code: JavaHolders.Phantom<Code>)

    data class TextBox<T>(@field:QueryText val items: List<T>)

    data class MapTexts(val box: TextBox<Map<String, String>>)

    private val overrides = listOf(
        Code::class.java,
        ValuedIban::class.java,
        StrayIban::class.java,
        JavaStrayIban::class.java,
        DefaultIban::class.java,
        MetaStrayIban::class.java,
        JavaHolders.Holder::class.java,
        JavaHolders.Phantom::class.java,
    ).associate { it.name to """{"type":"string"}""" }

    private fun complete(fragment: Manifest): Manifest = SchemaIntrospector(javaClass.classLoader, overrides)
        .complete(fragment)

    @Suppress("UNCHECKED_CAST")
    private fun propertiesOf(type: Class<*>): Map<String, Map<String, Any?>> =
        SchemaIntrospectorFixtures.defOf(complete(stateFragment(type)), type)["properties"]
            as Map<String, Map<String, Any?>>

    private fun refusal(state: Class<*>): String =
        assertThrows<IllegalStateException> { complete(stateFragment(state)) }.message.orEmpty()

    private fun level(level: String) = mapOf("level" to level)

    @Test
    fun `an annotation class carrying @Sensitive should make the value type it annotates sensitive`() {
        propertiesOf(Tokens::class.java)["token"]!!["x-wow-sensitive"].assert().isEqualTo(level("confidential"))
        refusal(PlainSecrets::class.java).assert()
            .contains("@Sensitive on ${PlainSecret::class.java.name}: only a value type")
    }

    @Test
    fun `a value class's property should carry the @Sensitive of the getter it overrides, never loosening it`() {
        propertiesOf(NumberCards::class.java)["card"]!!["x-wow-sensitive"].assert().isEqualTo(level("confidential"))
        refusal(LooserNumberCards::class.java).assert()
            .contains("${LooserNumberCard::class.java.name}.number loosens", "${HasNumber::class.java.name}.number")
    }

    @Test
    fun `a type should be sensitive by the @JsonValue getter of an interface it implements, as Jackson writes it`() {
        StateJson.mapper.writeValueAsString(ValuedIban("c-1")).assert().isEqualTo("\"c-1\"")
        propertiesOf(ValuedIbans::class.java)["iban"]!!["x-wow-sensitive"].assert().isEqualTo(level("confidential"))
        StateJson.mapper.writeValueAsString(DefaultIban()).assert().isEqualTo("\"c-default\"")
        propertiesOf(DefaultIbans::class.java)["iban"]!!["x-wow-sensitive"].assert().isEqualTo(level("confidential"))
    }

    @Test
    fun `a value class whose property has no getter should be sensitive by its class`() {
        propertiesOf(PrivateCodes::class.java)["code"]!!["x-wow-sensitive"].assert().isEqualTo(level("display"))
    }

    @Test
    fun `a value class should be written by the property it wraps, not by a computed one beside it`() {
        propertiesOf(LabelledTexts::class.java)["label"]!!["x-wow-sensitive"].assert().isEqualTo(level("confidential"))
    }

    @Test
    fun `an override of a generic supertype's member should be sensitive by its own getter or by the overridden one`() {
        propertiesOf(ModelPhone::class.java)["phone"]!!["x-wow-sensitive"].assert().isEqualTo(level("confidential"))
        propertiesOf(BasePhone::class.java)["phone"]!!["x-wow-sensitive"].assert().isEqualTo(level("display"))
        propertiesOf(InheritedPhone::class.java)["phone"]!!["x-wow-sensitive"].assert()
            .isEqualTo(level("confidential"))
        propertiesOf(PublicPhone::class.java)["phone"]!!.containsKey("x-wow-sensitive").assert().isFalse()
    }

    @Test
    fun `a @Sensitive member a value type is not written by should fail the generation, naming both`() {
        refusal(StrayIbans::class.java).assert()
            .contains("@Sensitive on ${StrayIban::class.java.name}.raw", "${StrayIban::class.java.name}.text()")
        val javaIban = JavaStrayIban::class.java.name
        refusal(JavaStrayIbans::class.java).assert().contains("@Sensitive on $javaIban.value:", "$javaIban.value()")
        refusal(MetaStrayIbans::class.java).assert().contains("@Sensitive on ${MetaStrayIban::class.java.name}.raw")
    }

    @Test
    fun `a generic value class holding a sensitive type through its type parameter should fail the generation`() {
        refusal(WrappedCodes::class.java).assert()
            .contains("${WrappedCodes::class.java.name}.code holds", Wrapper::class.java.name, Code::class.java.name)
        refusal(JavaHeldCodes::class.java).assert()
            .contains("${JavaHeldCodes::class.java.name}.code holds", JavaHolders.Holder::class.java.name)
        listOf("text", "any", "anything", "tagged").forEach { name ->
            propertiesOf(WrappedTexts::class.java)[name]!!.containsKey("x-wow-sensitive").assert().describedAs(name)
                .isFalse()
        }
        propertiesOf(JavaPhantomCodes::class.java)["code"]!!.containsKey("x-wow-sensitive").assert().isFalse()
    }

    @Test
    fun `the @JsonValue method should be found over its bridge in either order the JVM lists them`() {
        val methods = JavaSuppliedIban::class.java.declaredMethods.filter { it.name == "get" }
        methods.size.assert().isEqualTo(2)
        listOf(methods, methods.reversed()).forEach { order ->
            ValueMember.jsonValueMethodAmong(order)!!.returnType.assert().isEqualTo(JavaIban::class.java)
        }
    }

    @Test
    fun `@QueryText on maps reached through a Java field's generics or a type parameter should fail the generation`() {
        listOf(JavaMapTexts::class.java, MapTexts::class.java).forEach { state ->
            refusal(state).assert().describedAs(state.name).contains("a map's values are matched by key")
        }
    }
}
