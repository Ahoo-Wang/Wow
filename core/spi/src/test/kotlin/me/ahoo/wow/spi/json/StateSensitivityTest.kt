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

package me.ahoo.wow.spi.json

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.KeepMaskStrategy
import me.ahoo.wow.api.query.annotation.Mask
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import org.junit.jupiter.api.Test
import tools.jackson.databind.JavaType
import tools.jackson.databind.cfg.MapperConfig
import tools.jackson.databind.introspect.Annotated
import tools.jackson.databind.introspect.AnnotatedClass
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.JacksonAnnotationIntrospector
import java.util.Optional

/**
 * What a state's class declares `@Sensitive` has a fingerprint of its own: it changes with each sensitive value, its
 * level and its mask, and the fingerprint of the JSON's shape, which a snapshot is read back by, with none of them.
 */
class StateSensitivityTest {
    data class Plain(val name: String, val phone: String)

    data class Displayed(
        val name: String,
        @field:Sensitive(SensitivityLevel.DISPLAY, mask = Mask(keepPrefix = 3, keepSuffix = 4)) val phone: String,
    )

    data class DisplayedByGetter(
        val name: String,
        @get:Sensitive(SensitivityLevel.DISPLAY, mask = Mask(keepPrefix = 3, keepSuffix = 4)) val phone: String,
    )

    data class Confidential(
        val name: String,
        @field:Sensitive(SensitivityLevel.CONFIDENTIAL, mask = Mask(keepPrefix = 3, keepSuffix = 4)) val phone: String,
    )

    data class LongerPrefix(
        val name: String,
        @field:Sensitive(SensitivityLevel.DISPLAY, mask = Mask(keepPrefix = 4, keepSuffix = 4)) val phone: String,
    )

    data class LongerSuffix(
        val name: String,
        @field:Sensitive(SensitivityLevel.DISPLAY, mask = Mask(keepPrefix = 3, keepSuffix = 5)) val phone: String,
    )

    data class ByStrategy(
        val name: String,
        @field:Sensitive(SensitivityLevel.DISPLAY, mask = Mask(strategy = KeepMaskStrategy::class)) val phone: String,
    )

    data class OtherField(
        @field:Sensitive(SensitivityLevel.DISPLAY, mask = Mask(keepPrefix = 3, keepSuffix = 4)) val name: String,
        val phone: String,
    )

    @Sensitive(SensitivityLevel.DISPLAY, mask = Mask(keepPrefix = 3, keepSuffix = 4))
    @Target(AnnotationTarget.FIELD, AnnotationTarget.PROPERTY_GETTER)
    @Retention(AnnotationRetention.RUNTIME)
    annotation class PhoneMark

    data class Marked(val name: String, @field:PhoneMark val phone: String)

    interface Reachable {
        @get:Sensitive(SensitivityLevel.DISPLAY, mask = Mask(keepPrefix = 3, keepSuffix = 4))
        val phone: String
    }

    data class Inheriting(val name: String, override val phone: String) : Reachable

    open class Person(
        val name: String,
        @field:Sensitive(SensitivityLevel.DISPLAY, mask = Mask(keepPrefix = 3, keepSuffix = 4)) open val phone: String,
    )

    class Customer(name: String, override val phone: String) : Person(name, phone)

    @JvmInline
    @Sensitive(SensitivityLevel.DISPLAY, mask = Mask(keepPrefix = 3, keepSuffix = 4))
    value class Phone(val value: String)

    @JvmInline
    value class Number(
        @field:Sensitive(SensitivityLevel.DISPLAY, mask = Mask(keepPrefix = 3, keepSuffix = 4)) val value: String,
    )

    @JvmInline
    value class Wrapping(val phone: Phone)

    class Written(
        @get:JsonValue
        @get:Sensitive(SensitivityLevel.DISPLAY, mask = Mask(keepPrefix = 3, keepSuffix = 4))
        val value: String,
    )

    class Typed(val name: String, val phone: Phone)

    class TypedByMember(val name: String, val phone: Number)

    class TypedTwice(val name: String, val phone: Wrapping)

    class TypedByJsonValue(val name: String, val phone: Written)

    class Tightened(
        val name: String,
        @field:Sensitive(SensitivityLevel.CONFIDENTIAL, mask = Mask(keepPrefix = 3, keepSuffix = 4)) val phone: Phone,
    )

    class Lists(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) val codes: List<String>)

    class Arrays(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) val codes: Array<String>)

    class Sequences(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) val codes: Iterable<String>)

    class Optionals(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) val codes: Optional<String>)

    class Scalar(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) val codes: String)

    class Maps(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) val codes: Map<String, String>)

    class PhoneList(val codes: List<Phone>)

    class Nested(val customer: Displayed, val others: List<Displayed>, val byName: Map<String, Displayed>)

    class Pairs(val both: Pair<Displayed, String>)

    data class Tree(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) val secret: String, val children: List<Tree>)

    data class Even(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) val secret: String, val children: List<Odd>)

    data class Odd(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) val secret: String, val children: List<Even>)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    @JsonSubTypes(
        JsonSubTypes.Type(CardPayment::class, name = "card"),
        JsonSubTypes.Type(CashPayment::class, name = "cash"),
    )
    sealed interface Payment

    data class CardPayment(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) val number: String) : Payment

    data class CashPayment(val amount: Int) : Payment

    class Paid(val payment: Payment)

    class PaidByCard(val payment: CardPayment)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    @JsonSubTypes(JsonSubTypes.Type(WrappedCard::class, name = "card"))
    sealed interface Wrapped

    data class WrappedCard(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) val number: String) : Wrapped

    class PaidWrapped(val payment: Wrapped)

    class CardByName(val card: CardPayment)

    class PaidByName(val payment: CardByName)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
    @JsonSubTypes(JsonSubTypes.Type(ListedCard::class, name = "card"))
    sealed interface Listed

    data class ListedCard(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) val number: String) : Listed

    class PaidListed(val payment: Listed)

    class PaidByCards(val payment: List<CardPayment>)

    class Pinned(val name: String) {
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        var pin: String = ""
    }

    class Unpinned(val name: String) {
        var pin: String = ""
    }

    class Hidden(val name: String) {
        @JsonIgnore
        @Transient
        var pin: String = ""
    }

    open class KotlinPrivatePhoneBase {
        @field:Sensitive(SensitivityLevel.CONFIDENTIAL)
        private val phone: String = ""

        protected fun readPhone(): String = phone
    }

    class KotlinPhoneFunctionSub : KotlinPrivatePhoneBase() {
        fun getPhone(): String = readPhone()
    }

    class KotlinExportFunction {
        @field:Sensitive(SensitivityLevel.CONFIDENTIAL)
        private val phone: String = ""

        @JsonProperty("phone")
        fun export(): String = phone
    }

    class KotlinUrlFunction {
        @field:Sensitive(SensitivityLevel.DISPLAY, mask = Mask(keepPrefix = 3, keepSuffix = 4))
        @Suppress("PropertyName", "VariableNaming")
        private val URL: String = ""

        fun getURL(): String = URL
    }

    class KotlinRawJsonValue {
        @field:Sensitive(SensitivityLevel.CONFIDENTIAL)
        private val raw: String = ""

        @JsonValue
        fun raw(): String = raw
    }

    class KotlinRawByValue(val value: KotlinRawJsonValue)

    private fun text(type: Class<*>): String = StateSensitivity.textOf(StatePlaces(StateJson.mapper).of(type))

    private inline fun <reified T> text(): String = text(T::class.java)

    @Test
    fun `a state without a sensitive value has the empty text, whatever it holds`() {
        text<Plain>().assert().isEmpty()
        text<Hidden>().assert().isEmpty()
        StateJson.sensitivityFingerprint(Plain::class.java).assert().isEqualTo("e3b0c44298fc1c14")
            .isEqualTo(StateJson.sensitivityFingerprint(CashPayment::class.java))
    }

    @Test
    fun `the text is each path to a sensitive value, with its level and mask`() {
        text<Displayed>().assert().isEqualTo("0: 6:.phone>1\n16:display keep 3 4")
        text<ByStrategy>().assert().isEqualTo(
            "display strategy ${KeepMaskStrategy::class.java.name}".let { "0: 6:.phone>1\n${it.length}:$it" },
        )
    }

    @Test
    fun `adding, removing or changing a sensitive value changes its fingerprint, and never the shape's`() {
        val types = listOf(
            Plain::class.java,
            Displayed::class.java,
            Confidential::class.java,
            LongerPrefix::class.java,
            LongerSuffix::class.java,
            ByStrategy::class.java,
            OtherField::class.java,
        )
        val fingerprints = types.map { StateJson.sensitivityFingerprint(it) }
        fingerprints.toSet().assert().hasSize(types.size)
        fingerprints.forEach { it.assert().hasSize(16) }
        types.map { StateJson.fingerprint(it) }.toSet().assert().hasSize(1)
        types.map { StateJson.shape(it) }.toSet().assert()
            .isEqualTo(setOf("{name:java.lang.String,phone:java.lang.String}"))
    }

    @Test
    fun `wherever a property's sensitivity is declared, its state's text is the same`() {
        val declared = text<Displayed>()
        text<DisplayedByGetter>().assert().isEqualTo(declared)
        text<Marked>().assert().isEqualTo(declared)
        text<Inheriting>().assert().isEqualTo(declared)
        text<Customer>().assert().isEqualTo(declared)
        text<Typed>().assert().isEqualTo(declared)
        text<TypedByMember>().assert().isEqualTo(declared)
        text<TypedTwice>().assert().isEqualTo(declared)
        text<TypedByJsonValue>().assert().isEqualTo(declared)
    }

    @Test
    fun `a property's own declaration holds over its value type's`() {
        text<Tightened>().assert().isEqualTo(text<Confidential>()).isNotEqualTo(text<Typed>())
    }

    @Test
    fun `a rule on what holds values is the rule of each value it holds`() {
        text<Lists>().assert().isEqualTo("0: 6:.codes>1\n0: 2:[]>2\n21:confidential keep 0 0")
        text<Arrays>().assert().isEqualTo(text<Lists>())
        text<Sequences>().assert().isEqualTo(text<Lists>())
        text<Maps>().assert().isEqualTo("0: 6:.codes>1\n0: 2:{}>2\n21:confidential keep 0 0")
        text<Optionals>().assert().isEqualTo(text<Scalar>())
        text<PhoneList>().assert().isEqualTo("0: 6:.codes>1\n0: 2:[]>2\n16:display keep 3 4")
    }

    @Test
    fun `a sensitive value is found in what the state holds, in lists and maps and a platform's class`() {
        text<Nested>().assert().contains(".customer", ".others", ".byName", ".phone").doesNotContain(".name")
        text<Pairs>().assert().contains(".both", ".first", ".phone").doesNotContain(".second")
    }

    @Test
    fun `two descriptions of the same paths have one text, wherever a recursive type begins again`() {
        text<Even>().assert().isEqualTo(text<Tree>()).isEqualTo(text<Odd>())
        text<Tree>().assert().contains(".children", ".secret")
    }

    @Test
    fun `a polymorphic value has the paths of each class it may be written as, where its type id stands`() {
        text<Paid>().assert().isEqualTo(text<PaidByCard>())
        text<PaidWrapped>().assert().isEqualTo(text<PaidByName>())
        text<PaidListed>().assert().isEqualTo(text<PaidByCards>())
    }

    @Test
    fun `a property that is read and never written is told as left out`() {
        text<Unpinned>().assert().isEmpty()
        text<Pinned>().assert().isEqualTo("0: 4:.pin>1\n9:writeOnly")
    }

    @Test
    fun `a value masked whole and one answered as null are told apart`() {
        StateSensitivity.ruleOf("confidential").assert().isEqualTo("confidential keep 0 0")
        StateSensitivity.redacted("confidential").assert().isEqualTo("confidential redact")
    }

    @Test
    fun `a Java is-getter finds the sensitive annotation on its private boolean field`() {
        val control = text<JavaSensitiveStates.FlagByGetter>()
        control.assert().isEqualTo("0: 7:.active>1\n21:confidential keep 0 0")
        text<JavaSensitiveStates.FlagByField>().assert().isEqualTo(control)
    }

    @Test
    fun `an overridden Java is-getter inherits the sensitive annotation from its superclass field`() {
        text<JavaSensitiveStates.InheritedFlagOverride>().assert()
            .isEqualTo(text<JavaSensitiveStates.FlagByGetter>())
    }

    @Test
    fun `a Java getter's field is the one Jackson names it by, whatever JSON name the getter is written under`() {
        text<JavaSensitiveStates.RenamedFlag>().assert().isEqualTo("0: 8:.renamed>1\n21:confidential keep 0 0")
        text<JavaSensitiveStates.TextByField>().assert().isEqualTo("0: 8:.isLabel>1\n21:confidential keep 0 0")
    }

    @Test
    fun `a Java getter of a name with capitals has the field Jackson joins it to`() {
        text<JavaSensitiveStates.CapitalsByField>().assert().isEqualTo("0: 4:.URL>1\n16:display keep 3 4")
        text<JavaSensitiveStates.SecondCapitalByField>().assert().isEqualTo("0: 7:.iPhone>1\n16:display keep 3 4")
    }

    @Test
    fun `a Java value written by its is-getter has the sensitive annotation of the field behind it`() {
        text<JavaSensitiveStates.FlagByValue>().assert().isEqualTo("0: 5:.flag>1\n21:confidential keep 0 0")
        text<JavaSensitiveStates.UrlByValue>().assert().isEqualTo("0: 4:.url>1\n16:display keep 3 4")
        text<JavaSensitiveStates.SecretByRecord>().assert().isEqualTo("0: 7:.secret>1\n21:confidential keep 0 0")
        text<JavaSensitiveStates.RawByValue>().assert().isEqualTo("0: 6:.value>1\n21:confidential keep 0 0")
    }

    @Test
    fun `a Java public field and a mixed field-and-getter class keep their sensitive annotations`() {
        text<JavaSensitiveStates.PublicField>().assert().isEqualTo("0: 7:.secret>1\n21:confidential keep 0 0")
        text<JavaSensitiveStates.MixedFieldAndGetter>().assert().isEqualTo("0: 7:.active>1\n21:confidential keep 0 0")
        text<JavaSensitiveStates.ConflictingIgnoredGetter>().assert()
            .isEqualTo("0: 7:.active>1\n21:confidential keep 0 0")
    }

    @Test
    fun `a Java JsonValue method of another name than its field's has that field only where the mapper says so`() {
        text<JavaSensitiveStates.ImplicitByValue>().assert().isEmpty()
        val customMapper = WowJson.builder()
            .annotationIntrospector(
                object : JacksonAnnotationIntrospector() {
                    override fun findImplicitPropertyName(config: MapperConfig<*>, member: AnnotatedMember): String? =
                        if (member.declaringClass == JavaSensitiveStates.ImplicitValue::class.java &&
                            member.name == "export"
                        ) {
                            "secret"
                        } else {
                            super.findImplicitPropertyName(config, member)
                        }
                },
            )
            .build()
        StateSensitivity.textOf(StatePlaces(customMapper).of(JavaSensitiveStates.ImplicitByValue::class.java)).assert()
            .isEqualTo("0: 6:.value>1\n21:confidential keep 0 0")
    }

    @Test
    fun `a Java getter has the sensitive annotation of a field a superclass declares without a getter`() {
        text<JavaSensitiveStates.GettersOfSuperFields>().assert()
            .isEqualTo("0: 4:.URL>1 7:.active>2\n16:display keep 3 4\n21:confidential keep 0 0")
        text<JavaSensitiveStates.MidGetterBase>().assert().isEqualTo("0: 7:.active>1\n16:display keep 0 0")
        text<JavaSensitiveStates.LeafGetterOverride>().assert().isEqualTo("0: 7:.active>1\n16:display keep 0 0")
    }

    @Test
    fun `the sensitive annotation of a Java getter's field further up holds over that of a getter it overrides`() {
        text<JavaSensitiveStates.LeafSensitiveOverride>().assert()
            .isEqualTo("0: 7:.active>1\n21:confidential keep 0 0")
        text<JavaSensitiveStates.Customer>().assert().isEqualTo("0: 6:.phone>1\n21:confidential keep 0 0")
        text<JavaSensitiveStates.State>().assert().isEqualTo("0: 4:.URL>1\n21:confidential keep 0 0")
    }

    @Test
    fun `a generic Java class has its getter's field by its type arguments, whichever of its types is met first`() {
        text<JavaSensitiveStates.TwoBoxes>().assert()
            .isEqualTo("0: 6:.bFlag>1\n0: 2:.x>2\n21:confidential keep 0 0")
        text<JavaSensitiveStates.TwoBoxesReversed>().assert()
            .isEqualTo("0: 6:.aFlag>1\n0: 2:.x>2\n21:confidential keep 0 0")
    }

    @Test
    fun `classes that inherit one Java getter each have the sensitive annotation of their own field`() {
        text<JavaSensitiveStates.SensitiveActivatable>().assert().isEqualTo("0: 7:.active>1\n21:confidential keep 0 0")
        text<JavaSensitiveStates.PlainActivatable>().assert().isEmpty()
        text<JavaSensitiveStates.BothActivatables>().assert()
            .isEqualTo("0: 10:.sensitive>1\n0: 7:.active>2\n21:confidential keep 0 0")
    }

    @Test
    fun `getters Jackson refuses to choose between do not hide the sensitive annotation of another`() {
        text<JavaSensitiveStates.ConflictingGettersByValue>().assert()
            .isEqualTo("0: 6:.value>1\n21:confidential keep 0 0")
    }

    @Test
    fun `a Java getter has the sensitive annotation of a field of another name that Jackson joins it to`() {
        text<JavaSensitiveStates.JoinedByJsonName>().assert().isEqualTo("0: 7:.joined>1\n21:confidential keep 0 0")
    }

    @Test
    fun `a Java JsonValue is-getter and a converted class resolve sensitive fields across types`() {
        text<JavaSensitiveStates.SuperFieldByValue>().assert().isEqualTo("0: 5:.flag>1\n16:display keep 0 0")
        text<JavaSensitiveStates.ConvertedFlag>().assert().isEqualTo("0: 7:.active>1\n21:confidential keep 0 0")
    }

    @Test
    fun `a converted Java class has the sensitive annotation of the field of what it is converted to`() {
        text<JavaSensitiveStates.Input>().assert().isEqualTo("0: 4:.URL>1\n21:confidential keep 0 0")
        text<JavaSensitiveStates.InputWithUrl>().assert().isEqualTo("0: 4:.URL>1\n21:confidential keep 0 0")
    }

    @Test
    fun `a Java class written as its superclass or its subclass has the sensitive annotation of that one's field`() {
        text<JavaSensitiveStates.WrittenAsSuperclass>().assert().isEqualTo("0: 4:.URL>1\n16:display keep 3 4")
        text<JavaSensitiveStates.WrittenAsSubclass>().assert().isEqualTo("0: 7:.active>1\n21:confidential keep 0 0")
    }

    @Test
    fun `a Java class written as its subclass has the sensitive annotation of the field beside an inherited getter`() {
        text<JavaSensitiveStates.SubclassWithUrl>().assert().isEqualTo("0: 4:.URL>1\n21:confidential keep 0 0")
        text<JavaSensitiveStates.WrittenAsSubclassWithUrl>().assert()
            .isEqualTo(text<JavaSensitiveStates.SubclassWithUrl>())
    }

    @Test
    fun `a Java class written as its generic superclass keeps the type arguments its getter's field depends on`() {
        text<JavaSensitiveStates.SubBooleanBox>().assert().isEqualTo("0: 2:.x>1\n21:confidential keep 0 0")
    }

    @Test
    fun `a Java class written as its superclass has the sensitive field its getter reads, not the one that hides it`() {
        text<JavaSensitiveStates.MidUrlBase>().assert().isEqualTo("0: 4:.URL>1\n21:confidential keep 0 0")
        text<JavaSensitiveStates.SubShadowingUrl>().assert().isEqualTo(text<JavaSensitiveStates.MidUrlBase>())
    }

    @Test
    fun `a computed Java getter, an inherited JsonValue getter and conflicting fields resolve safely`() {
        text<JavaSensitiveStates.ComputedFlag>().assert().isEqualTo("0: 9:.computed>1\n21:confidential keep 0 0")
        text<JavaSensitiveStates.SubFlagByValue>().assert()
            .isEqualTo("0: 5:.flag>1\n21:confidential keep 0 0")
        text<JavaSensitiveStates.ConflictingFields>().assert()
            .isEqualTo("0: 4:.dup>1\n21:confidential keep 0 0")
    }

    @Test
    fun `a failing serialization type refinement falls back to the declared type for a Java JsonValue getter`() {
        val customMapper = WowJson.builder()
            .annotationIntrospector(
                object : JacksonAnnotationIntrospector() {
                    override fun refineSerializationType(
                        config: MapperConfig<*>,
                        a: Annotated,
                        baseType: JavaType,
                    ): JavaType {
                        val isTarget = a is AnnotatedClass && baseType.rawClass == JavaSensitiveStates.FlagValue::class.java
                        require(!isTarget) { "simulated refinement failure" }
                        return super.refineSerializationType(config, a, baseType)
                    }
                },
            )
            .build()
        StateSensitivity.textOf(StatePlaces(customMapper).of(JavaSensitiveStates.FlagByValue::class.java)).assert()
            .isEqualTo("0: 5:.flag>1\n21:confidential keep 0 0")
    }

    @Test
    fun `plain Kotlin functions match same-class fields and never pick up private superclass fields`() {
        text<KotlinPhoneFunctionSub>().assert().isEmpty()
        text<KotlinExportFunction>().assert().isEmpty()
        text<KotlinUrlFunction>().assert().isEqualTo("0: 4:.URL>1\n16:display keep 3 4")
        text<KotlinRawByValue>().assert().isEqualTo("0: 6:.value>1\n21:confidential keep 0 0")
    }

    @Test
    fun `a custom serializer delegating its format visit to another Java type resolves that type's sensitive field`() {
        text<JavaSensitiveStates.SerializedInput>().assert().isEqualTo(text<JavaSensitiveStates.Output>())
        StateJson.shape(JavaSensitiveStates.SerializedInput::class.java).assert()
            .isEqualTo(StateJson.shape(JavaSensitiveStates.Output::class.java))
        text<JavaSensitiveStates.SerializedInputByTypeHint>().assert().isEqualTo(text<JavaSensitiveStates.Output>())
        StateJson.shape(JavaSensitiveStates.SerializedInputByTypeHint::class.java).assert()
            .isEqualTo(StateJson.shape(JavaSensitiveStates.Output::class.java))
        text<JavaSensitiveStates.SerializedSameInterfaceInput>().assert()
            .isEqualTo(text<JavaSensitiveStates.Output>())
        text<JavaSensitiveStates.SerializedToPlainOutput>().assert().isEqualTo(text<JavaSensitiveStates.PlainOutput>())
        text<JavaSensitiveStates.FluentIssued>().assert().isEqualTo("0: 7:.issued>1\n21:confidential keep 0 0")
    }
}
