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
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JsonGenerator
import tools.jackson.databind.JsonNode
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonSerialize
import java.util.Optional

/** A state whose any-getter's map holds nullable values of a sensitive value type. */
class NullableIbanExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, ExtraIban?> = emptyMap()
}

/** A state whose any-getter's map holds sets of a sensitive value type. */
class IbanSetExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, Set<ExtraIban>> = emptyMap()
}

/** A state whose any-getter's map holds arrays of a sensitive value type. */
class IbanArrayExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, Array<ExtraIban>> = emptyMap()
}

/** A state whose any-getter's map holds optionals of a sensitive value type. */
class IbanOptionalExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, Optional<ExtraIban>> = emptyMap()
}

/** A state whose any-getter's map holds maps of a sensitive value type. */
class IbanMapExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, Map<String, ExtraIban>> = emptyMap()
}

/** A class that holds the sensitive class two levels down. */
data class ExtraPurse(val owner: String, val wallet: ExtraWallet)

/** A state whose any-getter's map holds the sensitive class two levels down. */
class PurseExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, ExtraPurse> = emptyMap()
}

/** A payment of listed subtypes, one of which holds a sensitive value type. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
@JsonSubTypes(
    JsonSubTypes.Type(ExtraCash::class, name = "cash"),
    JsonSubTypes.Type(ExtraTransfer::class, name = "transfer"),
)
interface ExtraPayment

/** A payment in cash: nothing sensitive. */
data class ExtraCash(val amount: Int) : ExtraPayment

/** A payment by transfer, to a sensitive account. */
data class ExtraTransfer(val iban: ExtraIban) : ExtraPayment

/** A state whose any-getter's map holds a polymorphic type, one subtype of which holds a sensitive value type. */
class PaymentExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, ExtraPayment> = emptyMap()
}

/** A map of a sensitive value type, a class of its own. */
class IbanEntries : LinkedHashMap<String, ExtraIban>()

/** A state whose any-getter returns a subtype of `Map` whose values are a sensitive value type. */
class SubtypeExtras(val sku: String) {
    @JsonAnyGetter
    fun entries(): IbanEntries = IbanEntries()
}

/** A generic value class, its value of its type parameter. */
@JvmInline
value class ExtraWrapper<T>(val value: T)

/** A state whose any-getter's map holds a generic value class that holds a sensitive value type. */
class WrappedIbanExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, ExtraWrapper<ExtraIban>> = emptyMap()
}

/** An open class whose any-getter's values are of its type parameter. */
class ExtraBox<T>(val label: String) {
    @get:JsonAnyGetter
    val more: Map<String, T> = emptyMap()
}

/** A state that holds the generic open class once of a sensitive value type and once of strings. */
class BoxedExtras(val sku: String, val names: ExtraBox<String>, val ibans: ExtraBox<ExtraIban>)

/** A state that holds the generic open class of strings alone. */
class PlainBoxedExtras(val sku: String, val names: ExtraBox<String>)

/** A generic class whose any-getter's map holds arrays, the class not using its type parameter there. */
abstract class ArrayExtrasBase<T>(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, Array<String>> = emptyMap()
}

/** A state that binds the generic class's type parameter. */
class ArrayExtras(sku: String) : ArrayExtrasBase<Int>(sku)

/** A state whose any-getter's map holds JSON trees. */
class TreeNodeExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, JsonNode> = emptyMap()
}

/** A value class that holds nothing sensitive. */
@JvmInline
value class ExtraCode(val value: String)

/** A state whose any-getter's map holds a value class with nothing sensitive. */
class CodeExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, ExtraCode> = emptyMap()
}

/** A writer of its own, writing the value as its text. */
class CodeWriter : ValueSerializer<SerializedCode>() {
    override fun serialize(value: SerializedCode, gen: JsonGenerator, ctxt: SerializationContext) {
        gen.writeString(value.code)
    }
}

/** A class written by a serializer of its own. */
@JsonSerialize(using = CodeWriter::class)
class SerializedCode(val code: String)

/** A state whose any-getter's map holds a class written by a serializer of its own. */
class SerializedCodeExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, SerializedCode> = emptyMap()
}

/** A class written as its `@JsonValue` member, nothing sensitive. */
class ValueCode(@get:JsonValue val code: String)

/** A state whose any-getter's map holds a class written as its `@JsonValue` member. */
class ValueCodeExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, ValueCode> = emptyMap()
}

/** A map that also carries an any-getter: Wow's JSON writes it as a map, its entries never as an any-getter's. */
class AnyGetterMap : HashMap<String, String>() {
    @JsonAnyGetter
    fun more(): Map<String, ExtraIban> = emptyMap()
}

/** A state that holds the map class. */
class AnyGetterMapHolder(val sku: String, val bag: AnyGetterMap)

/** A state with a sensitive property beside an any-getter of strings. */
class SecretBesideExtras(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) val pin: String) {
    @get:JsonAnyGetter
    val extras: Map<String, String> = emptyMap()
}

/** A state with a property of a sensitive value type beside an any-getter of strings. */
class IbanBesideExtras(val iban: ExtraIban) {
    @get:JsonAnyGetter
    val extras: Map<String, String> = emptyMap()
}

/** A state whose any-getter of a class with a sensitive property is disabled: the map is a property, its values masked. */
class DisabledCardExtras(val sku: String) {
    @get:JsonAnyGetter(enabled = false)
    val extras: Map<String, ExtraCard> = emptyMap()
}

/**
 * The shapes of an any-getter's values the build reads (#7771): through containers, a generic owner's bindings, a
 * generic value class, listed subtypes and a `Map` subtype; the values it cannot read; and the classes it leaves as they
 * were, an any-getter Wow's JSON does not write among them.
 */
class AnyGetterValueShapesTest {
    private fun refusal(type: Class<*>): String = assertThrows<IllegalStateException> {
        SchemaIntrospector(javaClass.classLoader).complete(stateFragment(type))
    }.message.orEmpty()

    private fun generates(type: Class<*>) = SchemaIntrospector(javaClass.classLoader).complete(stateFragment(type))

    private fun open(type: Class<*>) {
        defOf(generates(type), type)["additionalProperties"].assert().isEqualTo(true)
    }

    private fun refusesIban(type: Class<*>) {
        refusal(type).assert().contains(
            "${type.name}'s any-getter extras holds the @Sensitive value type ${ExtraIban::class.java.name}",
        )
    }

    @Test
    fun `a sensitive value type in a nullable value, a set, an array, an optional or a nested map is refused`() {
        refusesIban(NullableIbanExtras::class.java)
        refusesIban(IbanSetExtras::class.java)
        refusesIban(IbanArrayExtras::class.java)
        refusesIban(IbanOptionalExtras::class.java)
        refusesIban(IbanMapExtras::class.java)
    }

    @Test
    fun `a sensitive property two levels down is refused`() {
        refusal(PurseExtras::class.java).assert().contains(
            "${PurseExtras::class.java.name}'s any-getter extras holds the @Sensitive value " +
                "${ExtraPurse::class.java.name}.wallet.card.number",
        )
    }

    @Test
    fun `a polymorphic type one of whose listed subtypes holds a sensitive value is refused`() {
        refusal(PaymentExtras::class.java).assert()
            .contains("${PaymentExtras::class.java.name}'s any-getter extras holds the @Sensitive value ")
            .contains("${ExtraPayment::class.java.name}.iban")
    }

    @Test
    fun `an any-getter that returns a subtype of Map is read by the subtype's values`() {
        refusal(SubtypeExtras::class.java).assert().contains(
            "${SubtypeExtras::class.java.name}'s any-getter entries holds the @Sensitive value type " +
                ExtraIban::class.java.name,
        )
    }

    @Test
    fun `a generic value class that holds a sensitive value type is refused, as a property of it is`() {
        refusal(WrappedIbanExtras::class.java).assert().contains(
            "${WrappedIbanExtras::class.java.name}'s any-getter extras holds the @Sensitive value type " +
                "${ExtraIban::class.java.name} through the type parameter of the generic value class " +
                ExtraWrapper::class.java.name,
        )
    }

    @Test
    fun `a generic open class is read for each use, by the type arguments it is used with`() {
        val refused = refusal(BoxedExtras::class.java)
        refused.assert().contains(
            "${ExtraBox::class.java.name}<${ExtraIban::class.java.name}>'s any-getter more holds the @Sensitive " +
                "value type ${ExtraIban::class.java.name}",
        )
        refused.assert().doesNotContain("${ExtraBox::class.java.name}<java.lang.String>")
        generates(PlainBoxedExtras::class.java)
    }

    @Test
    fun `an any-getter a generic superclass declares, of arrays, generates as before`() {
        open(ArrayExtras::class.java)
    }

    @Test
    fun `Java any-getters of a generic array and of a lower-bounded wildcard are read by their bounds`() {
        refusal(JavaCardArrayExtras::class.java).assert().contains(
            "${JavaCardArrayExtras::class.java.name}'s any-getter entries holds the @Sensitive value " +
                "${JavaSecretCard::class.java.name}.number",
        )
        refusal(JavaIbanSuperExtras::class.java).assert().contains(
            "${JavaIbanSuperExtras::class.java.name}'s any-getter entries holds the @Sensitive value type " +
                ExtraIban::class.java.name,
        )
    }

    @Test
    fun `values of unknown kind, a JSON tree, are read as such and generate as before`() {
        open(TreeNodeExtras::class.java)
    }

    @Test
    fun `a value class with nothing sensitive is read whole, as one value, and generates as before`() {
        open(CodeExtras::class.java)
    }

    @Test
    fun `values the build cannot describe are refused, naming the class and its any-getter first`() {
        refusal(SerializedCodeExtras::class.java).assert().startsWith(
            "Sensitive values among the entries of an any-getter: ${SerializedCodeExtras::class.java.name}'s " +
                "any-getter extras holds values the build cannot read for sensitive ones: ",
        )
        refusal(ValueCodeExtras::class.java).assert().startsWith(
            "Sensitive values among the entries of an any-getter: ${ValueCodeExtras::class.java.name}'s " +
                "any-getter extras holds values the build cannot read for sensitive ones: ",
        )
    }

    @Test
    fun `an any-getter Wow's JSON does not write, a map class's, is not read`() {
        generates(AnyGetterMapHolder::class.java)
    }

    @Test
    fun `a sensitive property beside the any-getter generates as before`() {
        open(SecretBesideExtras::class.java)
    }

    @Test
    fun `a sensitive value type another property holds beside the any-getter generates as before`() {
        open(IbanBesideExtras::class.java)
    }

    @Test
    fun `a disabled any-getter of a class with a sensitive property is a property, and generates as before`() {
        generates(DisabledCardExtras::class.java)
    }
}
