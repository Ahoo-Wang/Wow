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
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.Access
import me.ahoo.wow.manifest.tools.AccessFragments.REFUSED
import me.ahoo.wow.manifest.tools.AccessFragments.UNMATCHED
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
    @JsonCreator constructor(@JsonProperty("region", access = WRITE_ONLY) region: String) : this(region, 0)
}

class FactoryCreatorRegion private constructor(@Access val region: String, val shelf: Int) {
    companion object {
        @JvmStatic
        @JsonCreator
        fun of(@JsonProperty("region", access = WRITE_ONLY) region: String) = FactoryCreatorRegion(region, 0)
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

/**
 * An access attribute whose member Wow's JSON reads and writes none of is refused by generating the Manifest (#7849),
 * as Jackson reads the state's class, whatever the marks: the shapes of #7849's table, each run first, a body read
 * into the state and the state written back by Wow's JSON, then generated. The table's last three, which Wow's JSON
 * writes, the generation takes, and the model processor refuses by their write-only marks, at compile time
 * ([AccessAttributeLayersTest] runs both).
 */
class WriteOnlyAttributesTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `an access attribute is refused exactly when Wow's JSON reads its property and writes none of it`(row: Row) {
        // Wow's JSON reads the attribute's property in every row; what it writes of it decides.
        val state = WowJson.mapper.readValue("""{"${row.attribute}":${row.value}}""", row.state)
        row.state.kotlin.memberProperties.single { it.name == row.attribute }.getter.call(state).toString().assert()
            .describedAs("${row.state.simpleName}: read").isEqualTo(row.value.trim('"'))
        val written = WowJson.mapper.valueToTree<JsonNode>(state)
        written.has(row.attribute).assert().describedAs("${row.state.simpleName}: written").isEqualTo(!row.refused)
        val refusal = accessRefusal(row.state, row.attribute)
        if (row.refused) {
            refusal.assert().describedAs(row.state.simpleName)
                .contains(REFUSED, named(row.state, row.attribute, "property ${row.attribute}"), WAY_OUT)
        } else {
            refusal.assert().describedAs(row.state.simpleName).isNull()
        }
    }

    /**
     * A row of #7849's table: the [state] holding the [attribute], whether the generation refuses it, and whether the
     * model processor does ([processorRefuses]); a body gives the attribute's property [value].
     */
    data class Row(
        val state: Class<*>,
        val refused: Boolean,
        val processorRefuses: Boolean,
        val attribute: String = "region",
        val value: String = "\"eu\"",
    ) {
        override fun toString(): String =
            "${state.simpleName}: the processor ${verdict(processorRefuses)} it, the generation ${verdict(refused)}"

        private fun verdict(refused: Boolean) = if (refused) "refuses" else "accepts"
    }

    @Test
    fun `every write-only attribute of a generation is named in one failure, with the way out once`() {
        val refusal = accessRefusal(
            TwoWriteOnly::class.java.name to listOf("region", "zone", "pin"),
            IgnoredGetterRegion::class.java.name to listOf("region"),
            PlainRegion::class.java.name to listOf("region"),
        )!!
        refusal.assert().startsWith(REFUSED).endsWith(WAY_OUT).contains(
            named(TwoWriteOnly::class.java, "region", "property region"),
            named(TwoWriteOnly::class.java, "zone", "property area", "area"),
            named(TwoWriteOnly::class.java, "pin", "function getCode", "code"),
            named(IgnoredGetterRegion::class.java, "region", "property region"),
        ).doesNotContain(PlainRegion::class.java.name)
        refusal.split(WAY_OUT).size.assert().isEqualTo(2)
    }

    @Test
    fun `an attribute no @Access member is, or a member the fragment does not list, stops the generation`() {
        accessRefusal(AttributeLess::class.java, "region").assert()
            .contains(
                UNMATCHED,
                "${AttributeLess::class.java.name} lists the attribute region, which no @Access member"
            )
        accessRefusal(PlainRegion::class.java).assert().contains(
            UNMATCHED,
            "${PlainRegion::class.java.name}'s @Access property region is the attribute region, which the fragment " +
                "does not list",
        )
        accessRefusal(OverloadedRegion::class.java).assert().isNull()
        accessRefusal(
            PlainRegion::class.java,
            "area"
        ).assert().contains("lists the attribute area", "is the attribute region")
    }

    companion object {
        @JvmStatic
        fun rows(): List<Row> = listOf(
            Row(IgnoredGetterRegion::class.java, refused = true, processorRefuses = false),
            Row(UndetectedGetterRegion::class.java, refused = true, processorRefuses = false),
            Row(InternalRegion::class.java, refused = true, processorRefuses = false),
            Row(IgnoredGetterNamedParameterRegion::class.java, refused = true, processorRefuses = false),
            Row(SecondaryCreatorRegion::class.java, refused = true, processorRefuses = false),
            Row(FactoryCreatorRegion::class.java, refused = true, processorRefuses = false),
            Row(PrimaryMarkedBesideSecondaryRegion::class.java, refused = false, processorRefuses = true),
            Row(PrimaryMarkedBesideFactoryRegion::class.java, refused = false, processorRefuses = true),
            Row(WriteOnlySetterIsOpen::class.java, refused = false, processorRefuses = true, "isOpen", "true"),
        )
    }
}
