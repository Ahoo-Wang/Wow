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

import com.tschuchort.compiletesting.SourceFile

internal const val PARITY_PKG = "sample.parity"
internal const val PARITY_LIB_PKG = "sample.paritylib"
internal const val PARITY_ACCESS_MARKER = "/*ACCESS*/"

internal data class SensitivityParityShape(
    val id: String,
    val description: String,
    val sensitive: Boolean,
    val memberName: String,
    val stateHeader: String = "",
    val stateBody: String = "",
    val propertyName: String = memberName,
    val isFunction: Boolean = false,
    val overrideTypes: List<String> = emptyList(),
)

private fun shape(
    id: String,
    description: String,
    sensitive: Boolean,
    memberName: String,
    stateBody: String = "",
    stateHeader: String = "",
    propertyName: String = memberName,
    isFunction: Boolean = false,
    overrideTypes: List<String> = emptyList(),
) = SensitivityParityShape(id, description, sensitive, memberName, stateHeader, stateBody, propertyName, isFunction, overrideTypes)

private val DIRECT_AND_META_SHAPES: List<SensitivityParityShape> = listOf(
    shape(
        "S01",
        "@field:Sensitive on String property",
        true,
        "s01",
        "$PARITY_ACCESS_MARKER @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val s01: String = \"\""
    ),
    shape(
        "S02",
        "@get:Sensitive on stored String property",
        true,
        "s02",
        "$PARITY_ACCESS_MARKER @get:Sensitive(SensitivityLevel.DISPLAY) val s02: String = \"\""
    ),
    shape(
        "S03",
        "@get:Sensitive on computed String property",
        true,
        "s03",
        "$PARITY_ACCESS_MARKER @get:Sensitive(SensitivityLevel.DISPLAY) val s03: String get() = department"
    ),
    shape(
        "S04",
        "@get:Sensitive on property typed by plain value class",
        true,
        "s04",
        "$PARITY_ACCESS_MARKER @get:Sensitive(SensitivityLevel.CONFIDENTIAL) val s04: PlainPhone = PlainPhone(\"1\")"
    ),
    shape(
        "S05",
        "meta-annotation @field:Secret on String property",
        true,
        "s05",
        "$PARITY_ACCESS_MARKER @field:Secret val s05: String = \"\""
    ),
    shape(
        "S06",
        "meta-annotation @get:GetterSecret on computed String property",
        true,
        "s06",
        "$PARITY_ACCESS_MARKER @get:GetterSecret val s06: String get() = department"
    ),
    shape(
        "S07",
        "meta-annotation @Secret on value class",
        true,
        "s07",
        "$PARITY_ACCESS_MARKER val s07: MetaToken = MetaToken(\"t\")"
    ),
    shape(
        "S08",
        "meta-annotation @Secret on enum class with @get:JsonValue",
        true,
        "s08",
        "$PARITY_ACCESS_MARKER val s08: MetaEnum = MetaEnum.TOP"
    ),
    shape(
        "S09",
        "meta-annotation @get:GetterSecret inherited from interface",
        true,
        "s09",
        "$PARITY_ACCESS_MARKER override val s09: String = \"\"",
        " : HasMetaSecret"
    ),
    shape(
        "S10",
        "typealias of @Sensitive on String property",
        true,
        "s10",
        "$PARITY_ACCESS_MARKER @field:AliasedSensitive(SensitivityLevel.DISPLAY) val s10: String = \"\""
    ),
    shape(
        "S11",
        "typealias of sensitive value class",
        true,
        "s11",
        "$PARITY_ACCESS_MARKER val s11: PhoneAlias = SecretPhone(\"1\")"
    ),
    shape(
        "S12",
        "typealias of nullable sensitive value class",
        true,
        "s12",
        "$PARITY_ACCESS_MARKER val s12: NullablePhoneAlias = null"
    ),
    shape(
        "S13",
        "typealias of List<SecretPhone>",
        true,
        "s13",
        "$PARITY_ACCESS_MARKER val s13: PhoneListAlias = emptyList()"
    ),
    shape(
        "S14",
        "typealias of @JsonValue-sensitive enum",
        true,
        "s14",
        "$PARITY_ACCESS_MARKER val s14: SecretEnumAlias = GetterJsonValueEnum.TOP"
    ),
)

private val INHERITANCE_SHAPES: List<SensitivityParityShape> = listOf(
    shape(
        "S15",
        "single interface @get:Sensitive",
        true,
        "s15",
        "$PARITY_ACCESS_MARKER override val s15: String = \"\"",
        " : SingleSecret"
    ),
    shape(
        "S16",
        "superclass @field:Sensitive overridden in subclass",
        true,
        "s16",
        "$PARITY_ACCESS_MARKER override val s16: String = \"\"",
        " : SecretFieldBase()"
    ),
    shape(
        "S17",
        "multi-interface override (Plain before Secret)",
        true,
        "s17",
        "$PARITY_ACCESS_MARKER override val s17: String = \"\"",
        " : PlainS17, SecretS17"
    ),
    shape(
        "S18",
        "multi-interface override (Secret before Plain)",
        true,
        "s18",
        "$PARITY_ACCESS_MARKER override val s18: String = \"\"",
        " : SecretS18, PlainS18"
    ),
    shape(
        "S19",
        "diamond inheritance with unmarked override branch first",
        true,
        "s19",
        "$PARITY_ACCESS_MARKER override val s19: String = \"\"",
        " : DiamondLeft, DiamondRight"
    ),
    shape(
        "S20",
        "asymmetric multi-interface with deep sensitive ancestor second",
        true,
        "s20",
        "$PARITY_ACCESS_MARKER override val s20: String = \"\"",
        " : PlainS20, MidSecretS20"
    ),
    shape(
        "S21",
        "plain superclass + sensitive interface (overridden)",
        true,
        "s21",
        "$PARITY_ACCESS_MARKER override val s21: String = \"\"",
        " : PlainBaseS21(), SecretS21"
    ),
    shape(
        "S22",
        "generic multi-interface (PlainModel<T> before SecretModel<T>) with String",
        true,
        "s22",
        "$PARITY_ACCESS_MARKER override val s22: String = \"\"",
        " : PlainModelS22<String>, SecretModelS22<String>"
    ),
    shape(
        "S23",
        "generic multi-interface (PlainModel<T> before SecretModel<T>) with plain value class",
        true,
        "s23",
        "$PARITY_ACCESS_MARKER override val s23: PlainPhone = PlainPhone(\"1\")",
        " : PlainModelS23<PlainPhone>, SecretModelS23<PlainPhone>"
    ),
    shape(
        "S53",
        "plain superclass property inherited without override alongside sensitive interface",
        true,
        "s53",
        stateHeader = " : PlainAccessBaseS53(), SecretS53"
    ),
)

private val VALUE_AND_ENUM_SHAPES: List<SensitivityParityShape> = listOf(
    shape(
        "S24",
        "@JvmInline @Sensitive value class",
        true,
        "s24",
        "$PARITY_ACCESS_MARKER val s24: SecretPhone = SecretPhone(\"1\")"
    ),
    shape(
        "S25",
        "@JvmInline value class with @get:Sensitive property",
        true,
        "s25",
        "$PARITY_ACCESS_MARKER val s25: GetterCard = GetterCard(\"1\")"
    ),
    shape(
        "S26",
        "@JvmInline value class with @field:Sensitive property",
        true,
        "s26",
        "$PARITY_ACCESS_MARKER val s26: FieldCard = FieldCard(\"1\")"
    ),
    shape(
        "S27",
        "@JvmInline value class inheriting @get:Sensitive from interface",
        true,
        "s27",
        "$PARITY_ACCESS_MARKER val s27: SingleInterfaceCard = SingleInterfaceCard(\"1\")"
    ),
    shape(
        "S28",
        "@JvmInline value class implementing Plain, Secret interfaces (plain first)",
        true,
        "s28",
        "$PARITY_ACCESS_MARKER val s28: PlainFirstCard = PlainFirstCard(\"1\")"
    ),
    shape(
        "S29",
        "@JvmInline value class implementing Secret, Plain interfaces (secret first)",
        true,
        "s29",
        "$PARITY_ACCESS_MARKER val s29: SecretFirstCard = SecretFirstCard(\"1\")"
    ),
    shape(
        "S30",
        "@JvmInline value class wrapping @JsonValue-sensitive enum",
        true,
        "s30",
        "$PARITY_ACCESS_MARKER val s30: WrappedSecretEnum = WrappedSecretEnum(GetterJsonValueEnum.TOP)"
    ),
    shape(
        "S31",
        "@JvmInline value class with @get:JsonValue @get:Sensitive computed property",
        true,
        "s31",
        "$PARITY_ACCESS_MARKER val s31: JsonValueCard get() = JsonValueCard(\"1\")",
        overrideTypes = listOf("$PARITY_PKG.JsonValueCard")
    ),
    shape(
        "S54",
        "constructor parameter of a value class with @JsonCreator and @get:JsonValue @get:Sensitive on what it holds",
        true,
        "s54",
        stateHeader = "($PARITY_ACCESS_MARKER val s54: StoredJsonValueCard = StoredJsonValueCard(\"1\"))",
        overrideTypes = listOf("$PARITY_PKG.StoredJsonValueCard")
    ),
    shape(
        "S55",
        "constructor parameter of a value class with @JsonCreator and @get:JsonValue @get:Sensitive computed property",
        true,
        "s55",
        stateHeader = "($PARITY_ACCESS_MARKER val s55: ReadJsonValueCard = ReadJsonValueCard(\"1\"))",
        overrideTypes = listOf("$PARITY_PKG.ReadJsonValueCard")
    ),
    shape(
        "S32",
        "@Sensitive enum class with @get:JsonValue",
        true,
        "s32",
        "$PARITY_ACCESS_MARKER val s32: ClassMarkedEnum = ClassMarkedEnum.TOP"
    ),
    shape(
        "S33",
        "enum sensitive only via @get:JsonValue @get:Sensitive property",
        true,
        "s33",
        "$PARITY_ACCESS_MARKER val s33: GetterJsonValueEnum = GetterJsonValueEnum.TOP"
    ),
    shape(
        "S34",
        "enum sensitive only via @field:JsonValue @field:Sensitive property",
        true,
        "s34",
        "$PARITY_ACCESS_MARKER val s34: FieldJsonValueEnum = FieldJsonValueEnum.TOP"
    ),
    shape(
        "S35",
        "enum sensitive only via cross-site @get:JsonValue @field:Sensitive property",
        true,
        "s35",
        "$PARITY_ACCESS_MARKER val s35: CrossSiteJsonValueEnum = CrossSiteJsonValueEnum.TOP"
    ),
    shape(
        "S36",
        "enum sensitive only via @get:JsonValue @get:Secret meta-annotation",
        true,
        "s36",
        "$PARITY_ACCESS_MARKER val s36: MetaJsonValueEnum = MetaJsonValueEnum.TOP"
    ),
    shape(
        "S37",
        "enum sensitive only via interface @get:JsonValue @get:Sensitive (overridden)",
        true,
        "s37",
        "$PARITY_ACCESS_MARKER val s37: InterfaceJsonValueEnum = InterfaceJsonValueEnum.TOP"
    ),
    shape(
        "S38",
        "enum sensitive only via interface @get:JsonValue @get:Sensitive (default getter)",
        true,
        "s38",
        "$PARITY_ACCESS_MARKER val s38: DefaultInterfaceJsonValueEnum = DefaultInterfaceJsonValueEnum.TOP"
    ),
    shape(
        "S39",
        "enum sensitive only via @get:JsonValue property typed by sensitive value class",
        true,
        "s39",
        "$PARITY_ACCESS_MARKER val s39: PhoneJsonValueEnum = PhoneJsonValueEnum.TOP",
        overrideTypes = listOf("$PARITY_PKG.PhoneJsonValueEnum")
    ),
    shape(
        "S40",
        "enum sensitive only via @JsonValue function returning sensitive value class",
        true,
        "s40",
        "$PARITY_ACCESS_MARKER val s40: PhoneFnJsonValueEnum = PhoneFnJsonValueEnum.TOP",
        overrideTypes = listOf("$PARITY_PKG.PhoneFnJsonValueEnum")
    ),
    shape(
        "S41",
        "enum sensitive only via @get:JsonValue returning another @JsonValue-sensitive enum",
        true,
        "s41",
        "$PARITY_ACCESS_MARKER val s41: NestedJsonValueEnum = NestedJsonValueEnum.TOP",
        overrideTypes = listOf("$PARITY_PKG.NestedJsonValueEnum")
    ),
)

private val CONTAINER_JAVA_LIB_AND_CONTROL_SHAPES: List<SensitivityParityShape> = listOf(
    shape(
        "S42",
        "List of @JsonValue-sensitive enum",
        true,
        "s42",
        "$PARITY_ACCESS_MARKER val s42: List<GetterJsonValueEnum> = listOf(GetterJsonValueEnum.TOP)"
    ),
    shape(
        "S43",
        "Set of multi-interface sensitive value class",
        true,
        "s43",
        "$PARITY_ACCESS_MARKER val s43: Set<PlainFirstCard> = setOf(PlainFirstCard(\"1\"))"
    ),
    shape(
        "S44",
        "Collection of sensitive value class",
        true,
        "s44",
        "$PARITY_ACCESS_MARKER val s44: Collection<SecretPhone> = listOf(SecretPhone(\"1\"))"
    ),
    shape(
        "S45",
        "nullable @JsonValue-sensitive enum",
        true,
        "s45",
        "$PARITY_ACCESS_MARKER val s45: GetterJsonValueEnum? = null"
    ),
    shape(
        "S46",
        "nullable @field:Sensitive String",
        true,
        "s46",
        "$PARITY_ACCESS_MARKER @field:Sensitive(SensitivityLevel.DISPLAY) val s46: String? = null"
    ),
    shape(
        "S47",
        "Java enum sensitive only via @JsonValue method",
        true,
        "s47",
        "$PARITY_ACCESS_MARKER val s47: JavaMethodSecretEnum = JavaMethodSecretEnum.TOP"
    ),
    shape(
        "S48",
        "Java enum sensitive only via @JsonValue field",
        true,
        "s48",
        "$PARITY_ACCESS_MARKER val s48: JavaFieldSecretEnum = JavaFieldSecretEnum.TOP"
    ),
    shape(
        "S49",
        "Java multi-interface getter (PlainJava before SecretJava)",
        true,
        "getS49",
        "$PARITY_ACCESS_MARKER override fun getS49(): String = department",
        " : JavaMultiParity.PlainS49, JavaMultiParity.SecretS49",
        propertyName = "s49",
        isFunction = true
    ),
    shape(
        "S50",
        "Java multi-interface getter (SecretJava before PlainJava)",
        true,
        "getS50",
        "$PARITY_ACCESS_MARKER override fun getS50(): String = department",
        " : JavaMultiParity.SecretS50, JavaMultiParity.PlainS50",
        propertyName = "s50",
        isFunction = true
    ),
    shape(
        "S51",
        "library-compiled @JsonValue-sensitive enum",
        true,
        "s51",
        "$PARITY_ACCESS_MARKER val s51: $PARITY_LIB_PKG.LibJsonValueEnum = $PARITY_LIB_PKG.LibJsonValueEnum.TOP"
    ),
    shape(
        "S52",
        "library-compiled multi-interface override (LibPlain before LibSecret)",
        true,
        "s52",
        "$PARITY_ACCESS_MARKER override val s52: String = \"\"",
        " : $PARITY_LIB_PKG.LibPlainS52, $PARITY_LIB_PKG.LibSecretS52"
    ),
    shape("C01", "plain String property", false, "c01", "$PARITY_ACCESS_MARKER val c01: String = \"\""),
    shape("C02", "plain nullable String property", false, "c02", "$PARITY_ACCESS_MARKER val c02: String? = null"),
    shape(
        "C03",
        "plain List<String> property",
        false,
        "c03",
        "$PARITY_ACCESS_MARKER val c03: List<String> = emptyList()"
    ),
    shape("C04", "plain enum class", false, "c04", "$PARITY_ACCESS_MARKER val c04: PlainEnum = PlainEnum.A"),
    shape(
        "C05",
        "plain enum with non-sensitive @get:JsonValue",
        false,
        "c05",
        "$PARITY_ACCESS_MARKER val c05: PlainJsonValueEnum = PlainJsonValueEnum.A"
    ),
    shape(
        "C06",
        "enum disabling interface @get:JsonValue @get:Sensitive via @get:JsonValue(false)",
        false,
        "c06",
        "$PARITY_ACCESS_MARKER val c06: DisabledJsonValueEnum = DisabledJsonValueEnum.TOP"
    ),
    shape(
        "C07",
        "plain @JvmInline value class wrapping String",
        false,
        "c07",
        "$PARITY_ACCESS_MARKER val c07: PlainPhone = PlainPhone(\"1\")"
    ),
    shape(
        "C08",
        "plain @JvmInline value class wrapping plain enum",
        false,
        "c08",
        "$PARITY_ACCESS_MARKER val c08: PlainWrappedEnum = PlainWrappedEnum(PlainEnum.A)"
    ),
    shape(
        "C09",
        "subclass non-overriding value-class property matching superclass private @get:Sensitive property",
        false,
        "c09",
        "$PARITY_ACCESS_MARKER val c09: PlainPhone = PlainPhone(\"1\")",
        " : PrivateSecretBase()"
    ),
    shape(
        "C10",
        "multi-interface override where neither interface is sensitive",
        false,
        "c10",
        "$PARITY_ACCESS_MARKER override val c10: String = \"\"",
        " : PlainC10A, PlainC10B"
    ),
)

internal fun sensitivityParityShapes(): List<SensitivityParityShape> =
    DIRECT_AND_META_SHAPES + INHERITANCE_SHAPES + VALUE_AND_ENUM_SHAPES + CONTAINER_JAVA_LIB_AND_CONTROL_SHAPES

internal val PARITY_VALUE_CLASS_OVERRIDES: List<String> = listOf(
    "$PARITY_PKG.SecretPhone",
    "$PARITY_PKG.PlainFirstCard",
    "$PARITY_PKG.SecretFirstCard",
    "$PARITY_PKG.GetterCard",
    "$PARITY_PKG.FieldCard",
    "$PARITY_PKG.SingleInterfaceCard",
    "$PARITY_PKG.MetaToken",
    "$PARITY_PKG.PlainPhone",
    "$PARITY_PKG.WrappedSecretEnum",
    "$PARITY_PKG.PlainWrappedEnum",
)

internal fun parityLibrarySource(): SourceFile = SourceFile.kotlin(
    "ParityLibrary.kt",
    """
    package $PARITY_LIB_PKG

    import com.fasterxml.jackson.annotation.JsonValue
    import me.ahoo.wow.api.query.annotation.Sensitive
    import me.ahoo.wow.api.query.annotation.SensitivityLevel

    enum class LibJsonValueEnum(
        @get:JsonValue
        @get:Sensitive(SensitivityLevel.CONFIDENTIAL)
        val code: String,
    ) {
        TOP("t"),
    }

    interface LibPlainS52 {
        val s52: String
    }

    interface LibSecretS52 {
        @get:Sensitive(SensitivityLevel.DISPLAY)
        val s52: String
    }
    """.trimIndent(),
)

private val PARITY_KOTLIN_TYPES = SourceFile.kotlin(
    "ParityTypes.kt",
    """
    package $PARITY_PKG

    import com.fasterxml.jackson.annotation.JsonCreator
    import com.fasterxml.jackson.annotation.JsonValue
    import me.ahoo.wow.api.annotation.BoundedContext
    import me.ahoo.wow.api.annotation.CreateAggregate
    import me.ahoo.wow.api.query.annotation.Sensitive
    import me.ahoo.wow.api.query.annotation.SensitivityLevel

    @BoundedContext(name = "parity")
    object ParityContext

    @CreateAggregate
    data class Draft(val department: String)
    data class Drafted(val department: String)

    @Sensitive(SensitivityLevel.CONFIDENTIAL)
    @Target(AnnotationTarget.CLASS, AnnotationTarget.FIELD, AnnotationTarget.PROPERTY_GETTER)
    @Retention(AnnotationRetention.RUNTIME)
    annotation class Secret

    @Sensitive(SensitivityLevel.CONFIDENTIAL)
    @Target(AnnotationTarget.PROPERTY_GETTER)
    @Retention(AnnotationRetention.RUNTIME)
    annotation class GetterSecret

    typealias AliasedSensitive = Sensitive

    @JvmInline value class PlainPhone(val value: String)
    @JvmInline @Sensitive(SensitivityLevel.DISPLAY) value class SecretPhone(val value: String)
    @JvmInline @Secret value class MetaToken(val value: String)
    @JvmInline value class GetterCard(@get:Sensitive(SensitivityLevel.CONFIDENTIAL) val value: String)
    @JvmInline value class FieldCard(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) val value: String)

    interface HasCardNumber { @get:Sensitive(SensitivityLevel.CONFIDENTIAL) val number: String }
    interface PlainCardNumber { val number: String }

    @JvmInline value class SingleInterfaceCard(override val number: String) : HasCardNumber
    @JvmInline value class PlainFirstCard(override val number: String) : PlainCardNumber, HasCardNumber
    @JvmInline value class SecretFirstCard(override val number: String) : HasCardNumber, PlainCardNumber

    @JvmInline
    value class JsonValueCard(val value: String) {
        @get:JsonValue
        @get:Sensitive(SensitivityLevel.CONFIDENTIAL)
        val masked: String
            get() = value
    }

    @JvmInline
    value class StoredJsonValueCard(
        @get:JsonValue
        @get:Sensitive(SensitivityLevel.CONFIDENTIAL)
        val value: String,
    ) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(text: String): StoredJsonValueCard = StoredJsonValueCard(text)
        }
    }

    @JvmInline
    value class ReadJsonValueCard(val value: String) {
        @get:JsonValue
        @get:Sensitive(SensitivityLevel.CONFIDENTIAL)
        val masked: String
            get() = value

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(text: String): ReadJsonValueCard = ReadJsonValueCard(text)
        }
    }

    enum class PlainEnum { A }
    enum class PlainJsonValueEnum(@get:JsonValue val code: String) { A("a") }
    @JvmInline value class PlainWrappedEnum(val level: PlainEnum)

    @Sensitive(SensitivityLevel.DISPLAY)
    enum class ClassMarkedEnum(@get:JsonValue val code: String) { TOP("t") }

    @Secret
    enum class MetaEnum(@get:JsonValue val code: String) { TOP("t") }

    enum class GetterJsonValueEnum(@get:JsonValue @get:Sensitive(SensitivityLevel.DISPLAY) val code: String) { TOP("t") }
    enum class FieldJsonValueEnum(@field:JsonValue @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val code: String) { TOP("t") }
    enum class CrossSiteJsonValueEnum(@get:JsonValue @field:Sensitive(SensitivityLevel.DISPLAY) val code: String) { TOP("t") }
    enum class MetaJsonValueEnum(@get:JsonValue @get:Secret val code: String) { TOP("t") }

    interface ValuedSecret {
        @get:JsonValue
        @get:Sensitive(SensitivityLevel.CONFIDENTIAL)
        val code: String
    }

    interface DefaultValuedSecret {
        @get:JsonValue
        @get:Sensitive(SensitivityLevel.CONFIDENTIAL)
        val code: String
            get() = "secret"
    }

    enum class InterfaceJsonValueEnum(override val code: String) : ValuedSecret { TOP("t") }
    enum class DefaultInterfaceJsonValueEnum : DefaultValuedSecret { TOP }
    enum class DisabledJsonValueEnum(@get:JsonValue(false) override val code: String) : ValuedSecret { TOP("t") }
    enum class PhoneJsonValueEnum(@get:JsonValue val phone: SecretPhone) { TOP(SecretPhone("1")) }
    enum class PhoneFnJsonValueEnum {
        TOP;

        @JsonValue
        fun phone(): SecretPhone = SecretPhone("1")
    }
    enum class NestedJsonValueEnum(@get:JsonValue val nested: GetterJsonValueEnum) {
        TOP(GetterJsonValueEnum.TOP);
        companion object {
            @JvmStatic
            @com.fasterxml.jackson.annotation.JsonCreator
            fun of(code: String): NestedJsonValueEnum = entries.first { it.nested.code == code }
        }
    }
    @JvmInline value class WrappedSecretEnum(val grade: GetterJsonValueEnum)

    typealias PhoneAlias = SecretPhone
    typealias NullablePhoneAlias = SecretPhone?
    typealias PhoneListAlias = List<SecretPhone>
    typealias SecretEnumAlias = GetterJsonValueEnum

    interface HasMetaSecret { @get:GetterSecret val s09: String }
    interface SingleSecret { @get:Sensitive(SensitivityLevel.CONFIDENTIAL) val s15: String }
    open class SecretFieldBase { @field:Sensitive(SensitivityLevel.DISPLAY) open val s16: String = "" }
    interface PlainS17 { val s17: String }
    interface SecretS17 { @get:Sensitive(SensitivityLevel.DISPLAY) val s17: String }
    interface SecretS18 { @get:Sensitive(SensitivityLevel.DISPLAY) val s18: String }
    interface PlainS18 { val s18: String }
    interface DiamondTop { @get:Sensitive(SensitivityLevel.DISPLAY) val s19: String }
    interface DiamondLeft : DiamondTop { override val s19: String }
    interface DiamondRight : DiamondTop
    interface PlainS20 { val s20: String }
    interface DeepSecretS20 { @get:Sensitive(SensitivityLevel.CONFIDENTIAL) val s20: String }
    interface MidSecretS20 : DeepSecretS20
    open class PlainBaseS21 { open val s21: String = "" }
    interface SecretS21 { @get:Sensitive(SensitivityLevel.DISPLAY) val s21: String }
    interface SecretS53 { @get:Sensitive(SensitivityLevel.DISPLAY) val s53: String }
    interface PlainModelS22<T> { val s22: T }
    interface SecretModelS22<T> { @get:Sensitive(SensitivityLevel.CONFIDENTIAL) val s22: T }
    interface PlainModelS23<T> { val s23: T }
    interface SecretModelS23<T> { @get:Sensitive(SensitivityLevel.CONFIDENTIAL) val s23: T }

    abstract class PrivateSecretBase {
        @Suppress("UnusedPrivateProperty")
        @get:Sensitive(SensitivityLevel.CONFIDENTIAL)
        private val c09: String
            get() = ""
    }

    interface PlainC10A { val c10: String }
    interface PlainC10B { val c10: String }
    """.trimIndent(),
)

private val PARITY_JAVA_SOURCES: List<SourceFile> = listOf(
    SourceFile.java(
        "JavaMethodSecretEnum.java",
        """
        package $PARITY_PKG;

        import com.fasterxml.jackson.annotation.JsonValue;
        import me.ahoo.wow.api.query.annotation.Sensitive;
        import me.ahoo.wow.api.query.annotation.SensitivityLevel;

        public enum JavaMethodSecretEnum {
            TOP("secret");
            private final String code;
            JavaMethodSecretEnum(String code) { this.code = code; }
            @JsonValue
            @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
            public String code() { return code; }
        }
        """.trimIndent(),
    ),
    SourceFile.java(
        "JavaFieldSecretEnum.java",
        """
        package $PARITY_PKG;

        import com.fasterxml.jackson.annotation.JsonValue;
        import me.ahoo.wow.api.query.annotation.Sensitive;
        import me.ahoo.wow.api.query.annotation.SensitivityLevel;

        public enum JavaFieldSecretEnum {
            TOP("secret");
            @JsonValue
            @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
            public final String code;
            JavaFieldSecretEnum(String code) { this.code = code; }
        }
        """.trimIndent(),
    ),
    SourceFile.java(
        "JavaMultiParity.java",
        """
        package $PARITY_PKG;

        import me.ahoo.wow.api.query.annotation.Sensitive;
        import me.ahoo.wow.api.query.annotation.SensitivityLevel;

        public final class JavaMultiParity {
            public interface PlainS49 { String getS49(); }
            public interface SecretS49 {
                @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
                String getS49();
            }
            public interface PlainS50 { String getS50(); }
            public interface SecretS50 {
                @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
                String getS50();
            }
        }
        """.trimIndent(),
    ),
)

internal fun parityCommonSources(): List<SourceFile> = listOf(PARITY_KOTLIN_TYPES) + PARITY_JAVA_SOURCES
