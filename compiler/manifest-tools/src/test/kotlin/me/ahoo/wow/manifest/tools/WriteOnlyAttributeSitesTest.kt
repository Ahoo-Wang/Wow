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

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonProperty.Access.READ_WRITE
import com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.Access
import me.ahoo.wow.manifest.tools.AccessFragments.REFUSED
import me.ahoo.wow.manifest.tools.AccessFragments.marked
import me.ahoo.wow.manifest.tools.AccessFragments.named
import me.ahoo.wow.manifest.tools.WriteOnlyAttributeSitesTest.Here.BUILDS
import me.ahoo.wow.manifest.tools.WriteOnlyAttributeSitesTest.Here.MARKED
import me.ahoo.wow.manifest.tools.WriteOnlyAttributeSitesTest.Here.MARKS
import me.ahoo.wow.manifest.tools.WriteOnlyAttributeSitesTest.Here.READ
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

@JacksonAnnotationsInside
@JsonProperty(access = WRITE_ONLY)
@Target(AnnotationTarget.FIELD, AnnotationTarget.ANNOTATION_CLASS)
annotation class AttrSecret

@JacksonAnnotationsInside
@AttrSecret
@Target(AnnotationTarget.FIELD)
annotation class AttrVaulted

class AttrField {
    @Access
    @field:JsonProperty(access = WRITE_ONLY)
    var region: String = ""
}

class AttrComputedGetter {
    @Access
    @get:JsonProperty(access = WRITE_ONLY)
    val phone: String get() = "p"
}

class AttrSetter {
    @Access
    @set:JsonProperty(access = WRITE_ONLY)
    var token: String = ""
}

class AttrUntargeted {
    @Access
    @JsonProperty(access = WRITE_ONLY)
    var plain: String = ""
}

class AttrBundled {
    @Access @field:AttrSecret
    var hidden: String = ""
}

class AttrBundledTwice {
    @Access @field:AttrVaulted
    var deep: String = ""
}

class AttrRenamedThenBundled {
    @Access
    @field:JsonProperty("coded")
    @field:AttrSecret
    var code: String = ""
}

class AttrGetterOfField {
    @field:JsonProperty(access = WRITE_ONLY)
    private var vault: String = ""

    @Access fun getVault(): String = vault
}

class AttrGetterOfShortField {
    @field:JsonProperty(access = WRITE_ONLY)
    private var x: String = ""

    @Access fun getX(): String = x
}

class AttrLowerGetterOfField {
    @field:JsonProperty(access = WRITE_ONLY)
    private var table: String = ""

    @Access fun gettable(): String = table
}

class AttrRenamedGetterMarkedSetter {
    @Access
    @get:JsonProperty("cipherText")
    @set:JsonProperty(access = WRITE_ONLY)
    var cipher: String = ""
}

interface AttrVault {
    @get:JsonProperty(access = WRITE_ONLY)
    val key: String

    @JsonProperty(access = WRITE_ONLY)
    fun code(): String
}

class AttrOverridesInterfaceGetter : AttrVault {
    @Access override val key: String get() = "k"

    override fun code(): String = "c"
}

class AttrOverridesInterfaceFunction : AttrVault {
    override val key: String get() = "k"

    @Access override fun code(): String = "c"
}

abstract class AttrSafe {
    @get:JsonProperty(access = WRITE_ONLY)
    abstract val pin: String
}

class AttrOverridesAbstractGetter : AttrSafe() {
    @Access override val pin: String get() = "p"
}

class AttrMarkedFunction(val department: String = "") {
    @Access
    @JsonProperty(access = WRITE_ONLY)
    fun secret(): String = department
}

class AttrParameter(@param:JsonProperty(access = WRITE_ONLY) @Access val given: String = "")

class AttrUntargetedParameter(@JsonProperty(access = WRITE_ONLY) @Access val held: String = "")

abstract class AttrLocated(@Access val located: String)

class AttrOwnParameterOfInherited(@param:JsonProperty(access = WRITE_ONLY) located: String = "") : AttrLocated(located)

abstract class AttrKept {
    @Access
    @field:JsonProperty(access = WRITE_ONLY)
    var kept: String = ""
}

class AttrInheritsField : AttrKept()

abstract class AttrSealed {
    @field:JsonProperty(access = WRITE_ONLY)
    private var sealed: String = ""

    @Access fun getSealed(): String = sealed
}

class AttrInheritsGetterOfField : AttrSealed()

class AttrReadWriteGetterMarkedSetter {
    @Access
    @get:JsonProperty(access = READ_WRITE)
    @set:JsonProperty(access = WRITE_ONLY)
    var shown: String = ""
}

class AttrReadWriteGetterMarkedField {
    @Access
    @get:JsonProperty(access = READ_WRITE)
    @field:JsonProperty(access = WRITE_ONLY)
    var mixed: String = ""
}

open class AttrShelf {
    @field:JsonProperty(access = WRITE_ONLY)
    open var moved: String = ""
}

class AttrRedeclaresField : AttrShelf() {
    @Access override var moved: String = ""
}

@JvmInline value class AttrPin(@JsonProperty(access = WRITE_ONLY) val value: String)

class AttrValueClassOfMarkedMember {
    @Access val badge: AttrPin get() = AttrPin("b")
}

class AttrReadWriteFunction(val department: String = "") {
    @Access
    @JsonProperty(access = READ_WRITE)
    fun shared(): String = department
}

class AttrBundledThenRenamed {
    @Access @field:AttrSecret
    @field:JsonProperty("shownCode")
    var shownCode: String = ""
}

class AttrNoGetterOfField {
    @field:JsonProperty(access = WRITE_ONLY)
    private var kept: String = ""

    @Access fun keptOf(): String = kept
}

class AttrKotlinIsOfField {
    @field:JsonProperty(access = WRITE_ONLY)
    private var flagged: Boolean = false

    @Access fun isFlagged(): Boolean = flagged
}

class AttrUpperGetterOfField {
    @field:JsonProperty(access = WRITE_ONLY)
    private var url: String = ""

    @Access fun getURL(): String = url
}

open class AttrPlacedShelf(@param:JsonProperty(access = WRITE_ONLY) @Access val placed: String = "")

class AttrInheritsMarkedSuperParameter : AttrPlacedShelf()

class AttrMarkedParameterReadWriteField(
    @param:JsonProperty(access = WRITE_ONLY) @field:JsonProperty(access = READ_WRITE) @Access val listed: String = "",
)

class AttrIgnored {
    @Access @JsonIgnore
    val region: String = ""
}

class AttrIgnoredComputed {
    @Access @get:JsonIgnore
    val orgPath: String get() = "/acme"
}

class AttrPlainFunction(val department: String = "") {
    @Access fun orgPath(): String = "/acme/$department"
}

class AttrJvmField {
    @JvmField
    @Access
    @field:JsonProperty(access = WRITE_ONLY)
    val pin: String = ""
}

class AttrSyntheticGetterOfField {
    @field:JsonProperty(access = WRITE_ONLY)
    private var vault: String = ""

    @Access
    @JvmSynthetic
    fun getVault(): String = vault
}

class AttrJavaField : JavaAccessSites.MarkedField()

class AttrJavaSetter : JavaAccessSites.MarkedSetter()

class AttrJavaBooleanField : JavaAccessSites.MarkedBooleanField()

class AttrJavaNonBooleanIs : JavaAccessSites.NonBooleanIs()

/**
 * The shapes `upstream/main`'s compiler refused or accepted by reading the marks (`AccessWriteOnlyTest`, and
 * `AccessTest`'s Java access methods), now rows of the generation's refusal (#7849), as Jackson reads each state: a
 * member Wow's JSON reads and writes none of ([READ]), a getter-only member whose getter or function says `WRITE_ONLY`
 * ([MARKED]); a member Wow's JSON writes, under a mark it does not take, which the write-only marks refuse
 * ([MARKS], #7835, on `main` too); and one that builds ([BUILDS]), `@JsonIgnore` and a plain function among them.
 *
 * Two of the compiler's rows are none here: `@field:JsonProperty(access = Marks.access)`, a non-constant argument KSP
 * read no value of, is no Kotlin that compiles; and a field marked with a bundle that bundles itself, whose
 * generation does not end (victools' walk of the meta-annotations loops on it, a defect of its own).
 */
class WriteOnlyAttributeSitesTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `an access attribute is refused as Jackson reads its state, whatever its marks`(row: Row) {
        val refusal = accessRefusal(row.state, row.attribute)
        when (row.here) {
            BUILDS -> refusal.assert().describedAs(row.toString()).isNull()
            MARKS -> refusal.assert().describedAs(row.toString())
                .contains("Write-only marks Wow's JSON does not take:", "${row.state.name}.${row.property}")
            READ -> refusal.assert().describedAs(row.toString())
                .contains(REFUSED, named(row.state, row.attribute, row.member))
            MARKED -> refusal.assert().describedAs(row.toString())
                .contains(REFUSED, named(row.state, row.attribute, row.member, marked(row.state, row.markedOn!!)))
        }
    }

    /** What the generation does with a row here. */
    enum class Here { READ, MARKED, MARKS, BUILDS }

    /**
     * A row: the [state], its [attribute] and [member] (`property region`, `function getVault`), whether
     * `upstream/main`'s compiler refused it, and what the generation does here; [markedOn] is the getter a [MARKED]
     * row names, [property] the property a [MARKS] row names.
     */
    data class Row(
        val state: Class<*>,
        val attribute: String,
        val member: String,
        val compilerRefused: Boolean,
        val here: Here,
        val markedOn: String? = null,
        val property: String = attribute,
    ) {
        override fun toString(): String =
            "${state.simpleName}.$attribute: the compiler ${if (compilerRefused) "refused" else "accepted"} it, $here"
    }

    companion object {
        private fun refused(state: Class<*>, attribute: String, member: String = "property $attribute") =
            Row(state, attribute, member, compilerRefused = true, here = READ)

        private fun refusedMarked(state: Class<*>, attribute: String, member: String, getter: String) =
            Row(state, attribute, member, compilerRefused = true, here = MARKED, markedOn = getter)

        private fun accepted(state: Class<*>, attribute: String, here: Here = BUILDS, property: String = attribute) =
            Row(state, attribute, "property $attribute", compilerRefused = false, here = here, property = property)

        @JvmStatic
        fun rows(): List<Row> = listOf(
            refused(AttrField::class.java, "region"),
            refusedMarked(AttrComputedGetter::class.java, "phone", "property phone", "getPhone"),
            refused(AttrSetter::class.java, "token"),
            refused(AttrUntargeted::class.java, "plain"),
            refused(AttrBundled::class.java, "hidden"),
            refused(AttrBundledTwice::class.java, "deep"),
            refused(AttrRenamedThenBundled::class.java, "code"),
            refused(AttrGetterOfField::class.java, "getVault", "function getVault"),
            refused(AttrGetterOfShortField::class.java, "getX", "function getX"),
            refused(AttrRenamedGetterMarkedSetter::class.java, "cipher"),
            refusedMarked(AttrOverridesInterfaceGetter::class.java, "key", "property key", "getKey"),
            refusedMarked(AttrOverridesInterfaceFunction::class.java, "code", "function code", "code"),
            refusedMarked(AttrOverridesAbstractGetter::class.java, "pin", "property pin", "getPin"),
            refusedMarked(AttrMarkedFunction::class.java, "secret", "function secret", "secret"),
            refused(AttrParameter::class.java, "given"),
            refused(AttrUntargetedParameter::class.java, "held"),
            refused(AttrOwnParameterOfInherited::class.java, "located"),
            refused(AttrInheritsField::class.java, "kept"),
            refused(AttrInheritsGetterOfField::class.java, "getSealed", "function getSealed"),
            refused(AttrJavaField::class.java, "getCode", "function getCode"),
            refused(AttrJavaSetter::class.java, "getToken", "function getToken"),
            refused(AttrJavaBooleanField::class.java, "isOpen", "function isOpen"),
            refused(JavaAccessSites.Direct::class.java, "getCode", "function getCode"),
            refused(AttrJvmField::class.java, "pin"),
            accepted(AttrReadWriteGetterMarkedSetter::class.java, "shown", MARKS),
            accepted(AttrReadWriteGetterMarkedField::class.java, "mixed", MARKS),
            accepted(AttrRedeclaresField::class.java, "moved", MARKS),
            accepted(AttrValueClassOfMarkedMember::class.java, "badge"),
            accepted(AttrReadWriteFunction::class.java, "shared"),
            accepted(AttrBundledThenRenamed::class.java, "shownCode"),
            accepted(AttrNoGetterOfField::class.java, "keptOf"),
            accepted(AttrKotlinIsOfField::class.java, "isFlagged"),
            accepted(AttrUpperGetterOfField::class.java, "getURL"),
            // The compiler took `gettable` as the getter of `table`, as a bean name; Jackson takes it as none.
            Row(AttrLowerGetterOfField::class.java, "gettable", "function gettable", compilerRefused = true, BUILDS),
            // So did it a synthetic `getVault`, which Jackson holds no member of: no getter, as a plain function.
            Row(
                AttrSyntheticGetterOfField::class.java,
                "getVault",
                "function getVault",
                compilerRefused = true,
                BUILDS
            ),
            accepted(AttrInheritsMarkedSuperParameter::class.java, "placed", MARKS),
            accepted(AttrMarkedParameterReadWriteField::class.java, "listed", MARKS),
            accepted(AttrJavaNonBooleanIs::class.java, "isNamed"),
            accepted(JavaAccessSites.DirectShown::class.java, "getShown"),
            accepted(AttrIgnored::class.java, "region"),
            accepted(AttrIgnoredComputed::class.java, "orgPath"),
            accepted(AttrPlainFunction::class.java, "orgPath"),
        )
    }
}
