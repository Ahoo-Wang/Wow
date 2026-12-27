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
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JsonGenerator
import tools.jackson.databind.JsonNode
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonSerialize
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference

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

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(key: String, value: Any?) = Unit
}

/** A state that holds the generic open class once of a sensitive value type and once of strings. */
class BoxedExtras(val sku: String, val names: ExtraBox<String>, val ibans: ExtraBox<ExtraIban>)

/** A state that holds the generic open class of strings alone. */
class PlainBoxedExtras(val sku: String, val names: ExtraBox<String>)

/** A generic class whose any-getter's map holds arrays, the class not using its type parameter there. */
abstract class ArrayExtrasBase<T>(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, Array<String>> = emptyMap()

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(key: String, value: Any?) = Unit
}

/** A state that binds the generic class's type parameter. */
class ArrayExtras(sku: String) : ArrayExtrasBase<Int>(sku)

/** A state whose any-getter's map holds JSON trees. */
class TreeNodeExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, JsonNode> = emptyMap()

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(key: String, value: Any?) = Unit
}

/** A value class that holds nothing sensitive. */
@JvmInline
value class ExtraCode(val value: String)

/** A state whose any-getter's map holds a value class with nothing sensitive. */
class CodeExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, ExtraCode> = emptyMap()

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(key: String, value: Any?) = Unit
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

/** A non-scalar payload written by [ValueCode]'s `@JsonValue` member, nothing sensitive. */
data class ValueCodeBox(val code: String)

/** A class written as its non-scalar `@JsonValue` member, nothing sensitive. */
class ValueCode(@get:JsonValue val box: ValueCodeBox)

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

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(key: String, value: Any?) = Unit
}

/** A state with a property of a sensitive value type beside an any-getter of strings. */
class IbanBesideExtras(val iban: ExtraIban) {
    @get:JsonAnyGetter
    val extras: Map<String, String> = emptyMap()

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(key: String, value: Any?) = Unit
}

/** A state whose any-getter of a class with a sensitive property is disabled: the map is a property, its values masked. */
class DisabledCardExtras(val sku: String) {
    @get:JsonAnyGetter(enabled = false)
    val extras: Map<String, ExtraCard> = emptyMap()
}

/** A state whose any-getter's map holds pairs of a sensitive value type and a string. */
class IbanPairExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, Pair<ExtraIban, String>> = emptyMap()
}

/** A state whose any-getter's map holds map entries of a sensitive value type. */
class IbanEntryExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, Map.Entry<String, ExtraIban>> = emptyMap()
}

/** A state whose any-getter's map holds atomic references of a sensitive value type. */
class IbanReferenceExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, AtomicReference<ExtraIban>> = emptyMap()
}

/** A value class that wraps a class with a sensitive property, written as the card's object. */
@JvmInline
value class ExtraCardHolder(val card: ExtraCard)

/** A state whose any-getter's map holds a value class that wraps a class with a sensitive property. */
class CardHolderExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, ExtraCardHolder> = emptyMap()
}

/** A state whose any-getter's map holds pairs of an open class, whose own any-getter holds a sensitive value. */
class BagPairExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, Pair<IbanBag, String>> = emptyMap()
}

/** A generic class whose any-getter's map holds its type parameter. */
abstract class TypedExtrasBase<T>(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, T> = emptyMap()
}

/** A state that binds the generic class's type parameter to a sensitive value type. */
class IbanTypedExtras(sku: String) : TypedExtrasBase<ExtraIban>(sku)

/** An interface whose getter is the any-getter, its map of its type parameter. */
interface TypedMore<T> {
    @get:JsonAnyGetter
    val extras: Map<String, T>
}

/** A state that implements the interface's any-getter with a sensitive value type. */
class IbanTypedMore(val sku: String) : TypedMore<ExtraIban> {
    override val extras: Map<String, ExtraIban> = emptyMap()
}

/** A class with a write-only sensitive property, which Wow's JSON does not write. */
data class ExtraPin(
    val label: String,
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @field:Sensitive(SensitivityLevel.CONFIDENTIAL)
    val pin: String,
)

/** A state whose any-getter's map holds a class with a write-only sensitive property. */
class PinExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, ExtraPin> = emptyMap()
}

/** A state that holds the generic open class of a sensitive value type, once nullable and once not. */
class NullableBoxedExtras(val sku: String, val maybe: ExtraBox<ExtraIban?>, val sure: ExtraBox<ExtraIban>)

/** A state whose any-getter's map holds atomic references of a class with a sensitive property. */
class CardReferenceExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, AtomicReference<ExtraCard>> = emptyMap()
}

/** A state whose any-getter's map holds optionals of a class with a sensitive property. */
class CardOptionalExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, Optional<ExtraCard>> = emptyMap()
}

/** A state whose any-getter's map holds lists of optionals of a class with a sensitive property. */
class CardOptionalListExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, List<Optional<ExtraCard>>> = emptyMap()
}

/** A state whose any-getter's map holds iterables of optionals of a class with a sensitive property. */
class CardOptionalIterableExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, Iterable<Optional<ExtraCard>>> = emptyMap()
}

/** A list that holds lists of itself. */
class ExtraChain : ArrayList<ExtraChain>()

/** A state whose any-getter's map holds a list that holds itself, no reference among its values, which stops the generator. */
class ChainExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, ExtraChain> = emptyMap()
}

/** A state whose any-getter's map holds a reference subclass that fixes its referent. */
class CardRefExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, CardRef> = emptyMap()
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
    fun `a sensitive value type in a nullable value, a set, an array or a nested map is refused`() {
        refusesIban(NullableIbanExtras::class.java)
        refusesIban(IbanSetExtras::class.java)
        refusesIban(IbanArrayExtras::class.java)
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
    fun `a Java any-getter of an upper-bounded wildcard is read by its bound`() {
        refusal(JavaCardExtendsExtras::class.java).assert().contains(
            "${JavaCardExtendsExtras::class.java.name}'s any-getter entries holds the @Sensitive value " +
                "${JavaSecretCard::class.java.name}.number",
        )
    }

    @Test
    fun `a Java any-getter of its method's own type variable holds values of unknown kind and generates as before`() {
        open(JavaMethodVariableExtras::class.java)
    }

    @Test
    fun `values of unknown kind, a JSON tree, are read as such and generate as before`() {
        open(TreeNodeExtras::class.java)
    }

    @Test
    fun `a value class with nothing sensitive is refused as a property of it is, unless its schema is declared`() {
        refusal(CodeExtras::class.java).assert().startsWith(
            "Values of an any-getter the build cannot read for sensitive values: ${CodeExtras::class.java.name}'s " +
                "any-getter extras: Jackson does not write ${ExtraCode::class.java.name} as an object",
        )
        val declared = mapOf(ExtraCode::class.java.name to """{"type":"string"}""")
        val introspector = SchemaIntrospector(javaClass.classLoader, declared)
        val manifest = introspector.complete(stateFragment(CodeExtras::class.java))
        defOf(manifest, CodeExtras::class.java)["additionalProperties"].assert().isEqualTo(true)
    }

    @Test
    fun `values written with a sensitive value inside a platform or value class are refused`() {
        listOf(IbanPairExtras::class.java, IbanEntryExtras::class.java, CardHolderExtras::class.java)
            .forEach { type -> refusal(type).assert().contains("${type.name}'s any-getter extras") }
        refusal(IbanEntryExtras::class.java).assert().isEqualTo(
            "Values of an any-getter the build cannot read for sensitive values: " +
                "${IbanEntryExtras::class.java.name}'s any-getter extras: Wow's JSON does not write " +
                "java.util.Map\$Entry, which they hold, as an object, and it is no scalar Wow describes, so its " +
                "schema would not be what is written: declare it in wow { schemaOverrides.put(" +
                "\"java.util.Map\$Entry\", \"<JSON Schema>\") } and give it a reader, or hold it as a String.",
        )
    }

    @Test
    fun `a list that holds itself among the values holds no reference, and is read on as a property of it is`() {
        refusal(ChainExtras::class.java).assert().startsWith(
            "Values of an any-getter the build cannot read for sensitive values: ${ChainExtras::class.java.name}'s " +
                "any-getter extras: Jackson does not write ${ExtraChain::class.java.name} as an object",
        )
    }

    @Test
    fun `a reference anywhere among the values is refused before anything is generated`() {
        listOf(
            IbanReferenceExtras::class.java,
            IbanOptionalExtras::class.java,
            CardReferenceExtras::class.java,
            CardOptionalExtras::class.java,
            CardOptionalListExtras::class.java,
            CardOptionalIterableExtras::class.java,
            CardRefExtras::class.java,
        ).forEach { type ->
            refusal(type).assert().startsWith(
                "References among the entries of an any-getter, which the build does not read: ${type.name}'s " +
                    "any-getter extras holds ",
            )
        }
    }

    @Test
    fun `an open class met only below a platform class is read for its own any-getter`() {
        refusal(BagPairExtras::class.java).assert().contains(
            "${IbanBag::class.java.name}'s any-getter more holds the @Sensitive value type ${ExtraIban::class.java.name}",
        )
    }

    @Test
    fun `a map of a type parameter is read by the use's argument, through a superclass or an interface's getter`() {
        refusesIban(IbanTypedExtras::class.java)
        refusesIban(IbanTypedMore::class.java)
    }

    @Test
    fun `a raw map in a generic owner, keyed by any class, stops the generation`() {
        // Its keys are Objects, which Wow's JSON writes by their toString (#7833).
        refusal(JavaRawBox::class.java).assert().contains(
            "${JavaRawBox::class.java.name}<java.lang.Object>'s any-getter entries: its entries are keyed by java.lang.Object",
        )
    }

    @Test
    fun `a write-only sensitive property among the values is refused, an entry being answered whole`() {
        refusal(PinExtras::class.java).assert().contains(
            "${PinExtras::class.java.name}'s any-getter extras holds the @Sensitive value ${ExtraPin::class.java.name}.pin",
        )
    }

    @Test
    fun `a use whose type argument is nullable is read once with the other, named as an author writes it`() {
        val refused = refusal(NullableBoxedExtras::class.java)
        val named = "${ExtraBox::class.java.name}<${ExtraIban::class.java.name}>'s any-getter more holds"
        refused.assert().contains(named).doesNotContain("Nullable")
        refused.split(named).size.assert().isEqualTo(2)
    }

    @Test
    fun `values the build cannot describe are refused, naming the class and its any-getter first`() {
        refusal(SerializedCodeExtras::class.java).assert().startsWith(
            "Values of an any-getter the build cannot read for sensitive values: " +
                "${SerializedCodeExtras::class.java.name}'s any-getter extras: Jackson ",
        )
        refusal(ValueCodeExtras::class.java).assert().startsWith(
            "Values of an any-getter the build cannot read for sensitive values: " +
                "${ValueCodeExtras::class.java.name}'s any-getter extras: Jackson ",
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
