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

import com.fasterxml.jackson.annotation.JsonAutoDetect
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonIncludeProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.Access
import me.ahoo.wow.manifest.tools.AccessFragments.REFUSED
import me.ahoo.wow.manifest.tools.AccessFragments.UNCHECKED
import me.ahoo.wow.manifest.tools.AccessFragments.WAY_OUT
import me.ahoo.wow.manifest.tools.AccessFragments.named
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.JsonNode
import kotlin.reflect.full.memberProperties

class IgnoredGetterRegion {
    @Access @get:JsonIgnore @set:JsonProperty
    var region: String = ""
}

@JsonAutoDetect(getterVisibility = JsonAutoDetect.Visibility.NONE)
class UndetectedGetterRegion(@Access val region: String = "")

class InternalRegion(@Access internal val region: String = "")

class IgnoredGetterNamedParameterRegion(@Access @get:JsonIgnore @param:JsonProperty("region") val region: String = "")

class SecondaryCreatorRegion(@Access val region: String, val shelf: Int) {
    @JsonCreator constructor(@JsonProperty("region", access = WRITE_ONLY) region: String = "") : this(region, 0)
}

class FactoryCreatorRegion private constructor(@Access val region: String, val shelf: Int) {
    companion object {
        @JvmStatic
        @JsonCreator
        fun of(@JsonProperty("region", access = WRITE_ONLY) region: String = "") = FactoryCreatorRegion(region, 0)
    }
}

class PrimaryMarkedBesideSecondaryRegion(
    @Access @param:JsonProperty(access = WRITE_ONLY) val region: String,
    val shelf: Int,
) {
    @JsonCreator constructor(@JsonProperty("region") region: String) : this(region, 0)
}

class PrimaryMarkedBesideFactoryRegion private constructor(
    @Access @param:JsonProperty(access = WRITE_ONLY) val region: String,
    val shelf: Int,
) {
    companion object {
        @JvmStatic
        @JsonCreator
        fun of(@JsonProperty("region") region: String) = PrimaryMarkedBesideFactoryRegion(region, 0)
    }
}

class WriteOnlySetterIsOpen {
    @Access
    @set:JsonProperty(access = WRITE_ONLY)
    var isOpen: Boolean = false
}

@JsonIgnoreProperties(value = ["region"], allowSetters = true)
class SettersAllowedRegion {
    @Access var region: String = ""
}

@JsonIgnoreProperties(value = ["region"], allowSetters = true)
class SettersAllowedCreatorRegion(@Access val region: String = "")

@JsonIgnoreProperties(value = ["region"], allowSetters = true)
abstract class SettersAllowing

class SettersAllowedBySuperclassRegion(@Access val region: String = "") : SettersAllowing()

@JsonIgnoreProperties("region")
class IgnoredCreatorRegion(@Access val region: String = "")

@JsonIncludeProperties("shelf")
class ExcludedRegion {
    @Access var region: String = ""
    var shelf: Int = 0
}

/** As [ExcludedRegion], a val: a var Wow's JSON neither reads nor writes is in no snapshot, refused (#9181). */
@JsonIncludeProperties("shelf")
class ExcludedValRegion {
    @Access val region: String = ""
    var shelf: Int = 0
}

/** Left out by the inclusions, though its own accessors would be read and not written: Wow's JSON does neither. */
@JsonIncludeProperties("shelf")
class ExcludedHiddenRegion {
    @Access @get:JsonIgnore @set:JsonProperty
    var region: String = ""
    var shelf: Int = 0
}

class GetterRenamedPin {
    @Access
    @get:JvmName("getPinCode")
    var pin: String = ""
}

class GetterUnnamedPin {
    @Access
    @get:JvmName("fetchPin")
    var pin: String = ""
}

class PlainRegion(@Access val region: String = "")

class TwoWriteOnly {
    @Access
    @field:JsonProperty(access = WRITE_ONLY)
    var region: String = ""

    @Access("zone")
    @set:JsonProperty(access = WRITE_ONLY)
    var area: String = ""

    @field:JsonProperty(access = WRITE_ONLY)
    private var code: String = ""

    @Access("pin")
    fun getCode(): String = code
}

class AttributeLess(val region: String = "")

abstract class OverloadingRegion {
    @Access
    fun region(prefix: String): String = prefix
}

/** A function named as one of its supertype's, which it does not override: the overload's `@Access` is not its own. */
class OverloadedRegion(val area: String = "eu") : OverloadingRegion() {
    fun region(): String = area
}

interface AttrCoding {
    fun code(): String
}

interface AttrAccessCoding {
    @Access fun code(): String
}

/** The processor takes the first supertype's declaration and lists no attribute; the generation checks `code`. */
class UnlistedCode : AttrCoding, AttrAccessCoding {
    override fun code(): String = "c"
}

interface AttrFarNamed {
    @Access("far")
    val code: String
}

abstract class AttrFarNaming : AttrFarNamed

interface AttrNearNamed {
    @Access("near")
    val code: String
}

/** Two inherited names for one member: the processor lists `far`, and the generation compares no name. */
class TwiceNamedCode(override val code: String = "c") : AttrFarNaming(), AttrNearNamed

/**
 * An `@Access` member whose value Wow's JSON reads and writes under none of its properties' names is refused by
 * generating the Manifest (#7849), as Jackson reads the state's class, whatever the marks: the shapes of #7849's table
 * and of the reads of #7859, each run first, a body read into the state and the state written back by Wow's JSON,
 * then generated. The state is refused before its attributes are asked of, for a value it reads and Wow's JSON writes
 * under no name it reads it by (#9143), which also refuses one written under another name (`internal`, a renamed
 * getter). The table's 7, 7b and 8, which Wow's JSON writes, the generation takes, and the model processor
 * refuses by their write-only marks at compile time ([AccessAttributeLayersTest] runs both).
 */
class WriteOnlyAttributesTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `an access attribute is refused exactly when Wow's JSON reads its value and writes it under no name`(row: Row) {
        val state = WowJson.mapper.readValue("""{"${row.attribute}":${row.value}}""", row.state)
        val value = row.state.kotlin.memberProperties.single { it.name == row.attribute }.getter.call(state)
        (value.toString() == row.value.trim('"')).assert().describedAs(
            "${row.state.simpleName}: read"
        ).isEqualTo(row.read)
        val written = WowJson.mapper.valueToTree<JsonNode>(state).properties()
            .any { (_, node) -> node.asString() == value.toString() && value.toString().isNotEmpty() }
        written.assert().describedAs("${row.state.simpleName}: written").isEqualTo(row.written)
        val refusal = accessRefusal(row.state, row.attribute)
        when {
            row.unwritten -> refusal.assert().describedAs(row.state.simpleName)
                .contains(AccessFragments.unwritten(row.state.name, row.property))
            row.unheld -> refusal.assert().describedAs(row.state.simpleName)
                .contains("States whose classes hold a value a sourcing function can assign")
                .contains("${row.state.name}#${row.property}")
            row.untakenMark -> refusal.assert().describedAs(row.state.simpleName)
                .contains("Write-only marks Wow's JSON does not take:")
                .doesNotContain(REFUSED)
            else -> refusal.assert().describedAs(row.state.simpleName).isNull()
        }
    }

    /**
     * A row: the [state] holding the [attribute], whether Wow's JSON reads its [value] from a body and writes the value
     * back under any name, and under another name than the [property] it reads it as ([renamed]); the generation
     * refuses the state when it reads and does not write under that name (#9143), and when the attribute is a var
     * Wow's JSON neither reads nor writes, which no snapshot holds ([unheld], #9181).
     */
    data class Row(
        val state: Class<*>,
        val read: Boolean,
        val written: Boolean,
        val attribute: String = "region",
        val value: String = "\"zz-7849\"",
        val untakenMark: Boolean = false,
        val renamed: Boolean = false,
        val property: String = attribute,
        val unheld: Boolean = false,
    ) {
        val unwritten: Boolean get() = read && (!written || renamed)

        override fun toString(): String =
            "${state.simpleName}: read ${if (read) "yes" else "no"}, written ${if (written) "yes" else "no"}"
    }

    @Test
    fun `every write-only member of a generation is named in one failure, with the way out once`() {
        // Asked of the check alone: the generation refuses these states first, for their unwritten values (#9143).
        val refusal = attributeRefusal(
            TwoWriteOnly::class.java.name to listOf("region", "zone", "pin"),
            IgnoredGetterRegion::class.java.name to listOf("region"),
            PlainRegion::class.java.name to listOf("region"),
        )!!
        refusal.assert().startsWith(REFUSED).endsWith(WAY_OUT).contains(
            named(TwoWriteOnly::class.java, "property region", "region"),
            named(TwoWriteOnly::class.java, "property area", "area"),
            named(TwoWriteOnly::class.java, "function getCode", "code"),
            named(IgnoredGetterRegion::class.java, "property region", "region"),
        ).doesNotContain(PlainRegion::class.java.name)
        refusal.split(WAY_OUT).size.assert().isEqualTo(2)
    }

    @Test
    fun `no name is compared with the fragment, and a listed state with no @Access member stops the generation`() {
        accessRefusal(AttributeLess::class.java, "region").assert()
            .contains(
                UNCHECKED,
                "${AttributeLess::class.java.name}, in which Kotlin reflection finds no @Access member"
            )
        accessRefusal(AttributeLess::class.java).assert().isNull()
        accessRefusal(PlainRegion::class.java).assert().isNull()
        accessRefusal(PlainRegion::class.java, "area").assert().isNull()
        accessRefusal(OverloadedRegion::class.java).assert().isNull()
        accessRefusal(UnlistedCode::class.java).assert().isNull()
        accessRefusal(TwiceNamedCode::class.java, "far").assert().isNull()
    }

    companion object {
        @JvmStatic
        fun rows(): List<Row> = listOf(
            Row(IgnoredGetterRegion::class.java, read = true, written = false),
            Row(UndetectedGetterRegion::class.java, read = true, written = false),
            // Written as region$<module>: answered under the mangled name.
            Row(InternalRegion::class.java, read = true, written = true, renamed = true),
            Row(IgnoredGetterNamedParameterRegion::class.java, read = true, written = false),
            Row(SecondaryCreatorRegion::class.java, read = true, written = false),
            Row(FactoryCreatorRegion::class.java, read = true, written = false),
            Row(PrimaryMarkedBesideSecondaryRegion::class.java, read = true, written = true, untakenMark = true),
            Row(PrimaryMarkedBesideFactoryRegion::class.java, read = true, written = true, untakenMark = true),
            Row(WriteOnlySetterIsOpen::class.java, read = true, written = true, "isOpen", "true"),
            Row(SettersAllowedRegion::class.java, read = true, written = false),
            Row(SettersAllowedCreatorRegion::class.java, read = true, written = false),
            Row(SettersAllowedBySuperclassRegion::class.java, read = true, written = false),
            Row(IgnoredCreatorRegion::class.java, read = false, written = false),
            Row(ExcludedValRegion::class.java, read = false, written = false),
            // Left out by the class's @JsonIncludeProperties: in no snapshot, refused before its attribute (#9213).
            Row(ExcludedRegion::class.java, read = false, written = false, unheld = true),
            // An ignored var: in no snapshot, refused before its attribute (#9181).
            Row(ExcludedHiddenRegion::class.java, read = false, written = false, unheld = true),
            Row(GetterRenamedPin::class.java, read = true, written = true, "pin", renamed = true),
            Row(GetterUnnamedPin::class.java, read = true, written = false, "pin"),
        )
    }
}
