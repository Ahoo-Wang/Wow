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

import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.CustomInclusionProbe
import me.ahoo.wow.manifest.tools.probe.NullContents
import org.junit.jupiter.api.Test
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

/** Additional reader-walk edge cases for [NullContents]. */
class NullContentsEdgeTest {
    data class ListOfLists(val rows: List<List<String?>>)

    data class ListOfStarMaps(val rows: List<Map<String, *>>)
    data class ListOfByteArrays(val items: List<ByteArray>)

    class RowsReader : ValueDeserializer<List<List<String?>>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): List<List<String?>> = emptyList()
    }

    class CustomAnyContentHolder {
        @JsonAnySetter
        @JsonDeserialize(contentUsing = RowsReader::class)
        val entries: MutableMap<String, List<List<String?>>> = linkedMapOf()
    }

    class FlattenedMethod {
        var sheet: ListOfLists? = null

        @JsonUnwrapped
        fun applySheet(value: ListOfLists) {
            sheet = value
        }
    }

    class ReadOnlyFlattened {
        @get:JsonUnwrapped
        val sheet: ListOfLists get() = ListOfLists(emptyList())
    }

    class IgnoredFlattened(
        @field:JsonIgnoreProperties("applySheet", "sheet")
        val holder: FlattenedMethod,
    )

    class DisabledUnwrapped {
        @field:JsonUnwrapped(enabled = false)
        var sheet: ListOfLists? = null
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Kind
    data class PlainKind(val note: String) : Kind
    data class PropertyTypeId(
        @param:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
        val kind: Kind,
    )

    class CustomRowsListReader : ValueDeserializer<CustomRowsList>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): CustomRowsList = CustomRowsList()
    }

    @JsonDeserialize(using = CustomRowsListReader::class)
    class CustomRowsList : ArrayList<List<String?>>()

    data class WithCustomRowsList(val rows: CustomRowsList)

    class JsonNodeAnySetter {
        @JsonAnySetter
        val extra: ObjectNode = JsonNodeFactory.instance.objectNode()
    }

    class SecretFilter {
        override fun equals(other: Any?): Boolean = other == "secret"
        override fun hashCode(): Int = "secret".hashCode()
    }

    class WholeCommandReader : ValueDeserializer<WholeCommand>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): WholeCommand {
            val node = p.readValueAsTree<ObjectNode>()
            val secret = node.get("filteredWriteOnly")?.asString() ?: "other"
            val kept = node.get("renamed")?.asString() ?: "ok"
            return WholeCommand("a", secret, kept)
        }
    }

    @JsonDeserialize(using = WholeCommandReader::class)
    data class WholeCommand(
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        val plainWriteOnly: String = "a",
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = SecretFilter::class)
        val filteredWriteOnly: String = "secret",
        @param:JsonProperty("renamed")
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = SecretFilter::class)
        val kept: String = "ok",
    )

    private fun asked(type: Class<*>): String =
        runCatching { NullContents.refuse(listOf(type), emptyList()) }.exceptionOrNull()?.message.orEmpty()

    @Test
    fun `partial star maps, primitive array lists, content readers, and unwrapped variants should be handled`() {
        asked(ListOfStarMaps::class.java).assert().contains("${ListOfStarMaps::class.java.name}.rows (")
        asked(ListOfByteArrays::class.java).assert().isEmpty()
        asked(CustomAnyContentHolder::class.java).assert().isEmpty()
        asked(WithCustomRowsList::class.java).assert().isEmpty()
        asked(JsonNodeAnySetter::class.java).assert().isEmpty()
        asked(FlattenedMethod::class.java).assert().contains(".rows (")
        asked(ReadOnlyFlattened::class.java).assert().isEmpty()
        asked(IgnoredFlattened::class.java).assert().isEmpty()
        asked(DisabledUnwrapped::class.java).assert().contains(".sheet.rows (")
        asked(PropertyTypeId::class.java).assert().isEmpty()
    }

    @Test
    fun `whole-read command should probe filtered write-only and renamed carried properties`() {
        val warnings = mutableListOf<String>()
        val error = runCatching {
            CustomInclusionProbe.refuse(emptyList(), listOf(WholeCommand::class.java), WrittenModels(), warnings::add)
        }.exceptionOrNull()?.message.orEmpty()
        error.assert().contains("${WholeCommand::class.java.name}#filteredWriteOnly")
    }
}
