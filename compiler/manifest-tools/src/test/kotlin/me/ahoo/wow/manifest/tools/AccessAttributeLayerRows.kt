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

import me.ahoo.wow.manifest.tools.AccessAttributeLayersTest.Layer.ATTRIBUTE
import me.ahoo.wow.manifest.tools.AccessAttributeLayersTest.Layer.BUILDS
import me.ahoo.wow.manifest.tools.AccessAttributeLayersTest.Layer.MARKS
import me.ahoo.wow.manifest.tools.AccessAttributeLayersTest.Layer.PROCESSOR
import me.ahoo.wow.manifest.tools.AccessAttributeLayersTest.Layer.QUERY_FIELDS
import me.ahoo.wow.manifest.tools.AccessAttributeLayersTest.Layer.UNWRITTEN
import me.ahoo.wow.manifest.tools.AccessAttributeLayersTest.Row

// The rows of [AccessAttributeLayersTest]: one source each, and who refuses it first.

/** Every row of [AccessAttributeLayersTest]. */
internal fun accessLayerRows(): List<Row> =
    table() + marked() + marked2() + bundledAndRenamed() + bundledAndRenamed2() + overridden() + overridden2() +
        generated() + names() + ignorals() + members() + accepted() + accepted2() + library()

private const val DEPT_ID = "@JvmInline value class DeptId(val value: String)"

/**
 * #7849's table: five shapes the processor takes, which Wow's JSON reads and writes under no name, one it writes
 * as `region$main`, and three the processor refuses.
 */
private fun table() = listOf(
    Row(
        "#7849 1",
        UNWRITTEN,
        "region",
        members = "@Access @get:J.JsonIgnore @set:JsonProperty var region = \"\""
    ),
    Row(
        "#7849 2",
        UNWRITTEN,
        "region",
        supertypes = "(@Access val region: String = \"\")",
        annotations = "@J.JsonAutoDetect(getterVisibility = J.JsonAutoDetect.Visibility.NONE)",
    ),
    // Written as region$main: answered under the mangled name.
    Row("#7849 3", UNWRITTEN, "region", supertypes = "(@Access internal val region: String = \"\")"),
    Row(
        "#7849 4",
        UNWRITTEN,
        "region",
        supertypes = "(@Access @get:J.JsonIgnore @param:JsonProperty(\"region\") val region: String = \"\")",
    ),
    Row(
        "#7849 5",
        UNWRITTEN,
        "region",
        supertypes = "(@Access val region: String = \"\", val shelf: Int = 0)",
        members = "@J.JsonCreator constructor(@JsonProperty(\"region\", access = JsonProperty.Access.WRITE_ONLY) " +
            "region: String = \"\") : this(region, 0)",
    ),
    Row(
        "#7849 6",
        UNWRITTEN,
        "region",
        supertypes = "(@Access val region: String = \"\", val shelf: Int = 0)",
        members = "companion object { @JvmStatic @J.JsonCreator fun of(@JsonProperty(\"region\", access = " +
            "JsonProperty.Access.WRITE_ONLY) region: String = \"\") = DocumentState(region, 0) }",
    ),
    Row(
        "#7849 7",
        PROCESSOR,
        "region",
        supertypes = "(@Access @param:WO val region: String = \"\", val shelf: Int = 0)",
        members = "@J.JsonCreator constructor(@JsonProperty(\"region\") region: String) : this(region, 0)",
    ),
    Row(
        "#7849 7b",
        PROCESSOR,
        "region",
        supertypes = "(@Access @param:WO val region: String = \"\", val shelf: Int = 0)",
        members = "companion object { @JvmStatic @J.JsonCreator fun of(@JsonProperty(\"region\") region: String) " +
            "= DocumentState(region, 0) }",
    ),
    Row("#7849 8", PROCESSOR, "isOpen", members = "@Access @set:WO var isOpen: Boolean = false"),
)

/** Marks on the member itself, which the processor reads from the source, where Jackson drops some. */
private fun marked() = listOf(
    Row(
        "S01",
        PROCESSOR,
        "secret",
        "function secret",
        "@Access @JvmSynthetic @WO fun secret(): String = department"
    ),
    Row(
        "S02",
        PROCESSOR,
        "pin",
        members = "@Access @get:JvmSynthetic @get:WO val pin: String get() = department"
    ),
    Row("S03", PROCESSOR, "pin", members = "@Access @field:J.JsonIgnore @field:WO var pin: String = \"\""),
    Row("S04", PROCESSOR, "pin", supertypes = "(@param:WO @field:J.JsonIgnore @Access val pin: String = \"\")"),
    Row("S04b", PROCESSOR, "pin", supertypes = "(@J.JsonIgnore @param:WO @Access val pin: String = \"\")"),
    Row(
        "S05",
        PROCESSOR,
        "dept",
        supertypes = "(@param:WO @Access val dept: DeptId = DeptId(\"\"))",
        extra = DEPT_ID,
    ),
    Row(
        "S06",
        PROCESSOR,
        "dept",
        members = "@Access @get:WO val dept: DeptId get() = DeptId(department)",
        extra = DEPT_ID,
    ),
    Row("S11", PROCESSOR, "isOpen", supertypes = "(@param:WO @Access val isOpen: Boolean = false)"),
    Row("S12", PROCESSOR, "isOpen", members = "@Access @field:WO var isOpen: Boolean = false"),
    Row(
        "S13",
        PROCESSOR,
        "pin",
        members = "@Access @get:J.JsonIgnore @set:J.JsonIgnore @set:WO var pin: String = \"\""
    ),
    Row("S14", PROCESSOR, "pin", supertypes = "(@param:WO @Access internal val pin: String = \"\")"),
)

/** The rest of [marked]. */
private fun marked2() = listOf(
    Row("S15", PROCESSOR, "pin", members = "@Access @get:WO internal val pin: String get() = department"),
    Row(
        "S16",
        PROCESSOR,
        "pin",
        members = "@JvmField @Access @field:J.JsonIgnore @field:WO val pin: String = \"\""
    ),
    Row("S17", PROCESSOR, "pin", members = "@Access @field:WO lateinit var pin: String"),
    Row("S20", PROCESSOR, "isSealed", "function isSealed", "@Access @WO fun isSealed(): Boolean = true"),
    Row("S21", PROCESSOR, "code", "function secret", "@Access(\"code\") @WO fun secret(): String = department"),
    Row(
        "S22",
        PROCESSOR,
        "pin",
        members = "@Access @get:J.JsonIgnore @get:WO val pin: String get() = department"
    ),
    Row("S41", PROCESSOR, "pin", members = "@Access @get:WO val pin: String = \"x\""),
    Row(
        "S42",
        PROCESSOR,
        "secret",
        "function secret",
        "@Access @JvmSynthetic @JsonProperty(\"secret\", access = JsonProperty.Access.WRITE_ONLY) " +
            "fun secret(): String = department",
    ),
    Row("S56", PROCESSOR, "pin", members = "@Access @J.JsonIgnore @field:WO var pin: String = \"\""),
    Row("S58", PROCESSOR, "pin", members = "@Access @get:JvmSynthetic @get:WO var pin: String = \"\""),
    Row("S59", PROCESSOR, "pin", members = "@Access @get:JvmSynthetic @field:WO var pin: String = \"\""),
    Row("S62", PROCESSOR, "isNamed", members = "@Access @field:WO var isNamed: String = \"\""),
)

/** Marks in a bundle, beside a creator, under a `@JvmName`, on a setter, and a getter's field's. */
private fun bundledAndRenamed() = listOf(
    Row(
        "S18",
        PROCESSOR,
        "pin",
        members = "@Access @get:GetSecret val pin: String get() = department",
        extra = BUNDLE
    ),
    Row(
        "S19",
        PROCESSOR,
        "secret",
        "function secret",
        "@Access @GetSecret fun secret(): String = department",
        extra = BUNDLE
    ),
    Row(
        "S23",
        PROCESSOR,
        "pin",
        members = "@Access @set:WO var pin: String get() = department; set(value) { department = value }",
    ),
    Row(
        "S24",
        PROCESSOR,
        "region",
        supertypes = "(@Access @param:WO val region: String = \"\", val shelf: Int = 0)",
        members = "@J.JsonCreator constructor(@JsonProperty(\"region\") region: String) : this(region, 0)",
    ),
    Row(
        "S33",
        PROCESSOR,
        "pin",
        members = "@Access @get:JvmName(\"fetchPin\") @get:WO val pin: String get() = department"
    ),
)

/** The rest of [bundledAndRenamed]. */
private fun bundledAndRenamed2() = listOf(
    Row(
        "S57",
        PROCESSOR,
        "pin",
        supertypes = "(@param:WO @field:Hide @Access val pin: String = \"\")",
        extra = "@J.JacksonAnnotationsInside @J.JsonIgnore @Target(AnnotationTarget.FIELD, " +
            "AnnotationTarget.ANNOTATION_CLASS) annotation class Hide",
    ),
    Row(
        "S70",
        PROCESSOR,
        "xCoord",
        members = "@Access @set:WO var xCoord: String get() = department; set(value) { department = value }",
    ),
    Row(
        "S70b",
        PROCESSOR,
        "eTag",
        members = "@Access @set:WO var eTag: String get() = department; set(value) { department = value }",
    ),
    Row(
        "S71",
        PROCESSOR,
        "xCoord",
        supertypes = "(@param:WO xCoord: String = \"\")",
        members = "@Access val xCoord: String get() = department",
    ),
    // Functions returning a write-only field's value that Jackson makes no getter of: `gettable` (lowercase after `get`,
    // matching Jackson 3's FirstCharBasedValidator so it builds, #7862), and a synthetic `getVault`.
    Row(
        "gettable",
        UNWRITTEN,
        "gettable",
        "function gettable",
        "@field:WO private var table: String = \"\"\n@Access fun gettable(): String = table",
        property = "table",
    ),
    Row(
        "synthetic getVault",
        PROCESSOR,
        "getVault",
        "function getVault",
        "@field:WO private var vault: String = \"\"\n@Access @JvmSynthetic fun getVault(): String = vault",
    ),
)

/** Marks on what the member overrides: an interface's, an abstract or open class's, generic or of a value class. */
private fun overridden() = listOf(
    Row(
        "S07",
        PROCESSOR,
        "key",
        supertypes = " : Owned<DeptId>",
        members = "@Access override val key: DeptId get() = DeptId(department)",
        extra = "$DEPT_ID\ninterface Owned<T> { @get:WO val key: T }",
    ),
    Row(
        "S08",
        PROCESSOR,
        "key",
        supertypes = " : Owned<String>",
        members = "@Access override val key: String get() = department",
        extra = "interface Owned<T> { @get:WO val key: T }",
    ),
    Row(
        "S30",
        PROCESSOR,
        "pin",
        supertypes = " : Ignoring()",
        members = "@Access @field:WO var pin: String = \"\"",
        extra = "@J.JsonIgnoreProperties(value = [\"pin\"]) abstract class Ignoring",
    ),
    Row(
        "S32",
        PROCESSOR,
        "secret",
        "function secret",
        supertypes = " : Secretive",
        extra = "interface Secretive { @Access @WO fun secret(): String = \"s\" }",
    ),
    Row(
        "S35",
        PROCESSOR,
        "pin",
        supertypes = " : Based()",
        members = "@Access override val pin: String get() = department",
        extra = "abstract class Based { @field:WO open val pin: String = \"b\" }",
    ),
    Row(
        "S39",
        PROCESSOR,
        "pin",
        supertypes = "(@param:WO @Access val pin: String = \"\") : Hidden()",
        extra = "@J.JsonAutoDetect(getterVisibility = J.JsonAutoDetect.Visibility.NONE, fieldVisibility = " +
            "J.JsonAutoDetect.Visibility.NONE) abstract class Hidden",
    ),
)

/** The rest of [overridden]. */
private fun overridden2() = listOf(
    Row(
        "S43",
        PROCESSOR,
        "pin",
        supertypes = " : Pinned",
        members = "@Access @get:JvmSynthetic override val pin: String get() = department",
        extra = "interface Pinned { @get:WO val pin: String }",
    ),
    Row(
        "S44",
        PROCESSOR,
        "code",
        "function code",
        supertypes = " : Coding",
        members = "@Access @JvmSynthetic override fun code(): String = department",
        extra = "interface Coding { @WO fun code(): String }",
    ),
    Row(
        "S52",
        PROCESSOR,
        "code",
        "function code",
        supertypes = " : Coding<DeptId>",
        members = "@Access override fun code(): DeptId = DeptId(department)",
        extra = "$DEPT_ID\ninterface Coding<T> { @WO fun code(): T }",
    ),
    Row(
        "S53",
        PROCESSOR,
        "key",
        supertypes = " : Owned",
        members = "@Access override val key: DeptId get() = DeptId(department)",
        extra = "$DEPT_ID\ninterface Owned { @get:WO val key: DeptId }",
    ),
    Row(
        "S54",
        PROCESSOR,
        "key",
        supertypes = " : Owned<DeptId>()",
        members = "@Access override val key: DeptId get() = DeptId(department)",
        extra = "$DEPT_ID\nabstract class Owned<T> { @get:WO abstract val key: T }",
    ),
    Row(
        "S55",
        PROCESSOR,
        "key",
        supertypes = "(@Access override val key: DeptId = DeptId(\"\")) : Owned<DeptId>",
        extra = "$DEPT_ID\ninterface Owned<T> { @get:WO val key: T }",
    ),
)

/** What no mark on the member shows, which the generation refuses: Wow's JSON reads a property of it, writes none. */
private fun generated() = listOf(
    Row(
        "S10",
        UNWRITTEN,
        "vaultCode",
        property = "vault",
        members = "@field:WO private var vault: String = \"\"\n" +
            "@Access val vaultCode: String @JvmName(\"getVault\") get() = vault",
    ),
    Row(
        "S26",
        UNWRITTEN,
        "vaultValue",
        "function vaultValue",
        property = "vault",
        members = "@field:WO private var vault: String = \"\"\n" +
            "@Access @JvmName(\"getVault\") fun vaultValue(): String = vault",
    ),
    Row(
        "S36",
        UNWRITTEN,
        "getTag",
        "function getTag",
        property = "tag",
        members = "private var tagValue: String = \"\"\n@Access fun getTag(): String = tagValue\n" +
            "@WO fun setTag(value: String) { tagValue = value }",
    ),
    Row(
        "S45",
        UNWRITTEN,
        "pin",
        property = "hidden",
        members = "@field:WO private var hidden: String = \"\"\n" +
            "@Access val pin: String @JvmName(\"getHidden\") get() = hidden",
    ),
    Row(
        "S46",
        MARKS,
        "pin",
        property = "pinValue",
        members = "@field:WO private var pinValue: String = \"\"\n" +
            "@Access @get:JsonProperty(\"pinValue\") val pin: String get() = pinValue",
    ),
)

/** A member's names apart from its Kotlin one: written under one of them, or under none (#7859's second read). */
private fun names() = listOf(
    Row("F01", UNWRITTEN, "pin", members = "@Access @get:JvmName(\"getPinCode\") var pin: String = \"PIN\""),
    Row(
        "F30",
        UNWRITTEN,
        "pin",
        members = "@Access @get:JvmName(\"fetchPin\") var pin: String = \"PIN\"",
    ),
    Row(
        "X5",
        UNWRITTEN,
        "xCoord",
        supertypes = "(@Access @get:J.JsonIgnore @param:JsonProperty(\"xCoord\") val xCoord: String = \"X\")",
    ),
    Row(
        "X6",
        UNWRITTEN,
        "xCoord",
        members = "@Access @get:J.JsonIgnore @set:JsonProperty var xCoord: String = \"X\""
    ),
    Row(
        "X7",
        UNWRITTEN,
        "xCoord",
        property = "XCoord",
        members = "@Access var xCoord: String @J.JsonIgnore get() = department; " +
            "@JsonProperty set(value) { department = value }",
    ),
    Row(
        "X8",
        UNWRITTEN,
        "eTag",
        members = "@Access @get:J.JsonIgnore @set:JsonProperty var eTag: String = \"E\""
    ),
    Row(
        "X9",
        UNWRITTEN,
        "url",
        "property URL",
        property = "URL",
        members = "@Access(\"url\") @get:J.JsonIgnore @set:JsonProperty var URL: String = \"U\"",
    ),
)

/** The class's `@JsonIgnoreProperties` and `@JsonIncludeProperties`, which Jackson applies to its serializer. */
private fun ignorals() = listOf(
    Row(
        "Q2i",
        UNWRITTEN,
        "region",
        members = "@Access var region: String = \"REG\"",
        annotations = "@J.JsonIgnoreProperties(value = [\"region\"], allowSetters = true)",
    ),
    Row(
        "Q2i2",
        UNWRITTEN,
        "region",
        supertypes = "(@Access val region: String = \"REG\")",
        annotations = "@J.JsonIgnoreProperties(value = [\"region\"], allowSetters = true)",
    ),
    Row(
        "Q2i3",
        UNWRITTEN,
        "region",
        supertypes = "(@Access val region: String = \"REG\") : Hiding()",
        extra = "@J.JsonIgnoreProperties(value = [\"region\"], allowSetters = true) abstract class Hiding",
    ),
    Row(
        "Q2q",
        BUILDS,
        "region",
        // A val: a var Wow's JSON neither reads nor writes is in no snapshot, which the build refuses (#9181).
        members = "@Access val region: String = \"REG\"",
        annotations = "@J.JsonIncludeProperties(value = [\"department\"])",
    ),
    Row(
        "D01",
        BUILDS,
        "region",
        members = "@Access @get:J.JsonIgnore val region: String = \"REG\"",
        annotations = "@J.JsonIgnoreProperties(value = [\"region\"], allowSetters = true)",
    ),
)

/**
 * Which members are checked, and the two known limits: any member that carries `@Access` or overrides one that
 * does, whatever the processor lists; an any-getter's key, over-refused; another member's getter, missed.
 */
private fun members() = listOf(
    Row(
        "N04",
        BUILDS,
        "code",
        supertypes = " : B(), I",
        members = "override val code: String = \"C\"",
        extra = "interface J { @Access(\"fromJ\") val code: String }\nabstract class B : J\n" +
            "interface I { @Access(\"fromI\") val code: String }",
    ),
    Row(
        "N13",
        BUILDS,
        "code",
        "function code",
        supertypes = " : I, K",
        members = "override fun code(): String = \"C\"",
        extra = "interface I { fun code(): String }\ninterface K { @Access fun code(): String }",
    ),
    Row(
        "N13d",
        BUILDS,
        "code",
        supertypes = " : B(), K",
        members = "override val code: String = \"C\"",
        extra = "abstract class B { abstract val code: String }\ninterface K { @Access val code: String }",
    ),
    // A supertype's private `@Access` member, which the state's own member of its name does not override.
    Row(
        "S27w",
        UNWRITTEN,
        "code",
        supertypes = " : Coded()",
        members = "@get:J.JsonIgnore @set:JsonProperty var code: String = \"x\"",
        extra = "abstract class Coded { @Access private val code: String = \"c\"; fun c() = code }",
    ),
    Row(
        "F18",
        ATTRIBUTE,
        "pin",
        members = "@Access @get:J.JsonIgnore @set:JsonProperty var pin: String = \"PIN\"\n" +
            "@J.JsonAnyGetter fun extras(): Map<String, Any> = mapOf(\"pin\" to pin)",
    ),
    Row(
        "Q2m",
        BUILDS,
        "region",
        members = "@Access @get:J.JsonIgnore @set:JsonProperty var region: String = \"REG\"\n" +
            "@get:JsonProperty(\"region\") val shown: String get() = \"SHOWN\"",
    ),
)

/** What both take, Wow's JSON writing each, and what the query fields' check stops. */
private fun accepted() = listOf(
    Row(
        "S07c",
        BUILDS,
        "key",
        supertypes = " : Owned<DeptId>",
        members = "@Access override val key: DeptId get() = DeptId(department)",
        extra = "$DEPT_ID\ninterface Owned<T> { val key: T }",
    ),
    Row(
        "S09",
        MARKS,
        "key",
        supertypes = " : Vault",
        members = "@Access @get:JsonProperty(\"key\") override val key: String get() = department",
        extra = "interface Vault { @get:WO val key: String }",
    ),
    Row(
        "S25",
        UNWRITTEN,
        "getOpen",
        "function getOpen",
        "@field:WO private val isOpen: Boolean = true\n@Access fun getOpen(): Boolean = isOpen",
        property = "isOpen",
    ),
    Row(
        "S27",
        BUILDS,
        "code",
        supertypes = " : Coded()",
        members = "val code: String = \"x\"",
        extra = "abstract class Coded { @Access private val code: String = \"c\"; fun c() = code }",
    ),
    Row(
        "S28",
        BUILDS,
        "code",
        supertypes = " : Coded()",
        members = "fun code(): String = \"x\"",
        extra = "abstract class Coded { @Access private fun code(): String = \"c\"; fun c() = code() }",
    ),
    Row(
        "S52c",
        BUILDS,
        "code",
        "function code",
        supertypes = " : Coding<DeptId>",
        members = "@Access override fun code(): DeptId = DeptId(department)",
        extra = "$DEPT_ID\ninterface Coding<T> { fun code(): T }",
    ),
    Row("S60", BUILDS, "isNamed", supertypes = "(@Access val isNamed: String = \"n\")"),
    Row("S61", BUILDS, "isNamed", members = "@Access val isNamed: String get() = department"),
    Row("S63", BUILDS, "url", supertypes = "(@Access(\"url\") val URL: String = \"u\")"),
)

/** The rest of [accepted]. */
private fun accepted2() = listOf(
    Row("S64", BUILDS, "url", members = "@Access(\"url\") var URL: String = \"u\""),
    Row("S65", BUILDS, "xCoord", supertypes = "(@Access val xCoord: String = \"x\")"),
    Row("S66", BUILDS, "xCoord", members = "@Access var xCoord: String = \"x\""),
    Row("S67", BUILDS, "eTag", members = "@Access val eTag: String = \"e\""),
    // The processor's query constant of a computed `xCoord` is `xCoord`, which the schema holds as `XCoord`.
    Row(
        "S68",
        QUERY_FIELDS,
        "xCoord",
        property = "STATE__X_COORD",
        members = "@Access val xCoord: String get() = department"
    ),
    Row("S69", BUILDS, "getXCode", "function getXCode", "@Access fun getXCode(): String = department"),
    Row(
        "S70c",
        QUERY_FIELDS,
        "xCoord",
        property = "STATE__X_COORD",
        members = "@Access var xCoord: String get() = department; set(value) { department = value }",
    ),
    Row(
        "ignored",
        BUILDS,
        "orgPath",
        members = "@Access @get:J.JsonIgnore val orgPath: String get() = department"
    ),
    Row("plain function", BUILDS, "orgPath", "function orgPath", "@Access fun orgPath(): String = department"),
)

/** Supertypes from a library, whose marks the processor reads from its classes. */
private fun library() = listOf(
    Row(
        "library field",
        PROCESSOR,
        "region",
        supertypes = " : lib.Shelf()",
        library = "package lib\nimport com.fasterxml.jackson.annotation.JsonProperty\n" +
            "import me.ahoo.wow.api.annotation.Access\n" +
            "abstract class Shelf { @Access @field:WO var region: String = \"\" }",
    ),
    Row(
        "library default getter",
        PROCESSOR,
        "label",
        supertypes = " : lib.Labelled",
        library = "package lib\nimport com.fasterxml.jackson.annotation.JsonProperty\n" +
            "import me.ahoo.wow.api.annotation.Access\n" +
            "interface Labelled { @Access @get:WO val label: String get() = \"l\" }",
    ),
    Row(
        "library getter overridden",
        PROCESSOR,
        "key",
        supertypes = " : lib.Owned",
        members = "@Access override val key: String get() = department",
        library = "package lib\nimport com.fasterxml.jackson.annotation.JsonProperty\n" +
            "interface Owned { @get:WO val key: String }",
    ),
    Row(
        "library function overridden",
        PROCESSOR,
        "code",
        "function code",
        supertypes = " : lib.Coding",
        members = "@Access override fun code(): String = department",
        library = "package lib\nimport com.fasterxml.jackson.annotation.JsonProperty\n" +
            "interface Coding { @WO fun code(): String }",
    ),
)

private const val BUNDLE = "@J.JacksonAnnotationsInside @WO @Target(AnnotationTarget.PROPERTY_GETTER, " +
    "AnnotationTarget.FUNCTION, AnnotationTarget.ANNOTATION_CLASS) annotation class GetSecret"
