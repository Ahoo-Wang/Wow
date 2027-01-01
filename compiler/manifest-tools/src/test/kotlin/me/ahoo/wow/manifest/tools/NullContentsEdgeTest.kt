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
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.model.JacksonReads
import me.ahoo.wow.manifest.tools.model.KotlinArguments
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.AnySetterValues
import me.ahoo.wow.manifest.tools.probe.CustomInclusionProbe
import me.ahoo.wow.manifest.tools.probe.NullContents
import me.ahoo.wow.manifest.tools.probe.UnsupportedShapes
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.exc.InvalidNullException
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import tools.jackson.databind.util.StdConverter
import java.util.Optional
import kotlin.reflect.full.memberProperties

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
    ) {
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = SecretFilter::class)
        val computedDerived: String get() = "secret"
    }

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

    data class ListOfIterables(val items: List<Iterable<String?>>)

    class NullableRowReader : ValueDeserializer<NullableRow>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): NullableRow = NullableRow()
    }

    @JsonDeserialize(using = NullableRowReader::class)
    class NullableRow : ArrayList<String?>()

    data class SheetOfCustomRows(val rows: List<NullableRow>)

    class CellsReader : ValueDeserializer<CustomCells>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): CustomCells = CustomCells(listOf(null))
    }

    @JvmInline
    @JsonDeserialize(using = CellsReader::class)
    value class CustomCells(val all: List<String?>)

    data class SheetOfCustomCells(val rows: List<CustomCells>)

    enum class Role { BUYER, SELLER, UNKNOWN }

    @JvmInline
    value class InlineRole(val role: Role)

    class DropSeller {
        override fun equals(other: Any?): Boolean = other == Role.SELLER
        override fun hashCode(): Int = Role.SELLER.hashCode()
    }

    data class AssignCommand(
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = DropSeller::class)
        val role: InlineRole = InlineRole(Role.BUYER),
    )

    class DropUnknown {
        override fun equals(other: Any?): Boolean = other == Role.UNKNOWN
        override fun hashCode(): Int = Role.UNKNOWN.hashCode()
    }

    data class SecretChild(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = DropUnknown::class)
        val role: Role = Role.BUYER,
    )

    class HiddenChildReader : ValueDeserializer<HiddenChildCommand>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): HiddenChildCommand =
            HiddenChildCommand("1", SecretChild(), emptyList(), Optional.empty(), 0)
    }

    @JsonDeserialize(using = HiddenChildReader::class)
    data class HiddenChildCommand(
        val id: String,
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        val secret: SecretChild,
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        val more: List<SecretChild> = emptyList(),
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        val opt: Optional<SecretChild> = Optional.empty(),
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        val count: Int = 0,
    ) {
        @get:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = SecretFilter::class)
        val computedTag: String get() = "secret"
    }

    data class Party(
        val name: String,
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = DropUnknown::class)
        val role: Role = Role.UNKNOWN,
    )

    class LossyPartyReader : ValueDeserializer<Party>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Party {
            val node = p.readValueAsTree<ObjectNode>()
            val role = node.get("role")?.asString()?.let(Role::valueOf) ?: Role.BUYER
            return Party(node.get("name")?.asString() ?: "", role)
        }
    }

    class PreservingPartyReader : ValueDeserializer<Party>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Party {
            val node = p.readValueAsTree<ObjectNode>()
            val role = node.get("role")?.asString()?.let(Role::valueOf) ?: Role.UNKNOWN
            return Party(node.get("name")?.asString() ?: "", role)
        }
    }

    data class LossyJoin(@param:JsonDeserialize(using = LossyPartyReader::class) val party: Party)
    data class PreservingJoin(@param:JsonDeserialize(using = PreservingPartyReader::class) val party: Party)
    data class MiddleParty(val party: Party)
    class MiddleReader : ValueDeserializer<MiddleParty>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): MiddleParty =
            MiddleParty(Party("x", Role.BUYER))
    }
    data class DeepJoin(@param:JsonDeserialize(using = MiddleReader::class) val middle: MiddleParty)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface PartyChoice
    data class WrappedParty(val party: Party) : PartyChoice
    class PartyChoiceReader : ValueDeserializer<PartyChoice>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): PartyChoice =
            WrappedParty(Party("x", Role.BUYER))
    }

    data class ContentReaderJoin(
        @param:JsonDeserialize(contentUsing = LossyPartyReader::class)
        val list: List<Party>,
        @param:JsonDeserialize(contentUsing = LossyPartyReader::class)
        val map: Map<String, Party>,
        @param:JsonDeserialize(contentUsing = LossyPartyReader::class)
        val ref: Optional<Party> = Optional.empty(),
        @param:JsonDeserialize(using = PartyChoiceReader::class)
        val choice: PartyChoice = WrappedParty(Party("x")),
    )

    class OpenAnyFiltered {
        private val held: MutableMap<String, String> = linkedMapOf()

        @JsonAnyGetter
        @JsonInclude(content = JsonInclude.Include.CUSTOM, contentFilter = SecretFilter::class)
        fun all(): Map<String, String> = held

        @JsonAnySetter
        fun put(key: String, value: String) {
            held[key] = value
        }
    }

    @Test
    fun `nested iterable, custom nested collections, value-class write-only, any-getter, and property readers`() {
        assertThrows<InvalidNullException> {
            StateJson.mapper.readValue("""{"items":[[null]]}""", ListOfIterables::class.java)
        }
        asked(ListOfIterables::class.java).assert().contains("${ListOfIterables::class.java.name}.items (")
        asked(SheetOfCustomRows::class.java).assert().isEmpty()
        asked(SheetOfCustomCells::class.java).assert().isEmpty()

        fun probeCommand(type: Class<*>): Pair<String, List<String>> {
            val warnings = mutableListOf<String>()
            val error = runCatching {
                CustomInclusionProbe.refuse(emptyList(), listOf(type), WrittenModels(), warnings::add)
            }.exceptionOrNull()?.message.orEmpty()
            return error to warnings
        }

        probeCommand(AssignCommand::class.java).first.assert().contains("${AssignCommand::class.java.name}#role")
        probeCommand(HiddenChildCommand::class.java).first.assert().contains("${SecretChild::class.java.name}#role")
        probeCommand(LossyJoin::class.java).first.assert().contains("${Party::class.java.name}#role")
        val preserving = probeCommand(PreservingJoin::class.java)
        preserving.first.assert().isEmpty()
        preserving.second.assert().isEmpty()
        val deep = probeCommand(DeepJoin::class.java)
        deep.first.assert().isEmpty()
        deep.second.assert().isNotEmpty()
        val contentReader = probeCommand(ContentReaderJoin::class.java)
        contentReader.first.assert().isEmpty()
        contentReader.second.assert().isNotEmpty()
        val openCmd = probeCommand(OpenAnyFiltered::class.java)
        (openCmd.first.isNotEmpty() || openCmd.second.isNotEmpty()).assert().isTrue()
        val stateWarnings = mutableListOf<String>()
        CustomInclusionProbe.refuse(
            listOf(OpenAnyFiltered::class.java),
            emptyList(),
            WrittenModels(),
            stateWarnings::add,
        )
        stateWarnings.assert().isNotEmpty()
    }

    data class BoxPage<T>(val items: List<T>)

    @JvmInline
    value class WrappedNullablePage(val page: BoxPage<String?>) {
        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(page: BoxPage<String?>): WrappedNullablePage = WrappedNullablePage(page)
        }
    }

    @JvmInline
    value class WrappedNonNullPage(val page: BoxPage<String>) {
        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(page: BoxPage<String>): WrappedNonNullPage = WrappedNonNullPage(page)
        }
    }

    data class WithWrappedNullablePage(val pages: List<WrappedNullablePage>)
    data class WithWrappedNonNullPage(val pages: List<WrappedNonNullPage>)

    data class LossyParty(
        val name: String,
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = DropUnknown::class)
        val role: Role = Role.BUYER,
    )

    class PreservingLossyPartyReader : ValueDeserializer<LossyParty>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): LossyParty {
            val node = p.readValueAsTree<ObjectNode>()
            val role = node.get("role")?.asString()?.let(Role::valueOf) ?: Role.UNKNOWN
            return LossyParty(node.get("name")?.asString() ?: "", role)
        }
    }

    data class TransferCommand(
        val from: LossyParty,
        @param:JsonDeserialize(using = PreservingLossyPartyReader::class)
        val to: LossyParty,
    )

    data class BothReadersFirst(
        @param:JsonDeserialize(using = LossyPartyReader::class) val a: Party,
        @param:JsonDeserialize(using = PreservingPartyReader::class) val b: Party,
    )

    data class BothReadersSecond(
        @param:JsonDeserialize(using = PreservingPartyReader::class) val a: Party,
        @param:JsonDeserialize(using = LossyPartyReader::class) val b: Party,
    )

    class EnvelopeReader : ValueDeserializer<Envelope>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Envelope =
            Envelope(Party("x", Role.BUYER), Party("y", Role.BUYER), WrappedParty(Party("x", Role.BUYER)))
    }

    @JsonDeserialize(using = EnvelopeReader::class)
    data class Envelope(
        val party: Party,
        @param:JsonDeserialize(using = LossyPartyReader::class)
        val other: Party = Party("y"),
        val choice: PartyChoice = WrappedParty(Party("x")),
    )
    data class EnvelopeCommand(val env: Envelope)

    data class ContentOnlyOnBean(
        @param:JsonDeserialize(contentUsing = LossyPartyReader::class)
        val party: Party,
    )

    data class StringFieldHolder(val raw: String)

    class SecretChildReader : ValueDeserializer<SecretChild>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): SecretChild = SecretChild(Role.BUYER)
    }

    data class WriteOnlyCustomChildCommand(
        val id: String,
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        @param:JsonDeserialize(using = SecretChildReader::class)
        val secret: SecretChild,
    )

    @Test
    fun `creator value-class page, mixed readers, class-level holder reader, and write-only custom child`() {
        asked(WithWrappedNullablePage::class.java).assert().contains(".items (")
        asked(WithWrappedNonNullPage::class.java).assert().isEmpty()

        fun probeCommand(type: Class<*>): Pair<String, List<String>> {
            val warnings = mutableListOf<String>()
            val error = runCatching {
                CustomInclusionProbe.refuse(emptyList(), listOf(type), WrittenModels(), warnings::add)
            }.exceptionOrNull()?.message.orEmpty()
            return error to warnings
        }

        probeCommand(TransferCommand::class.java).first.assert().contains("${LossyParty::class.java.name}#role")
        probeCommand(BothReadersFirst::class.java).first.assert().contains("${Party::class.java.name}#role")
        probeCommand(BothReadersSecond::class.java).first.assert().contains("${Party::class.java.name}#role")
        val env = probeCommand(EnvelopeCommand::class.java)
        env.first.assert().isEmpty()
        env.second.assert().isNotEmpty()
        probeCommand(ContentOnlyOnBean::class.java).second.assert().isNotEmpty()
        probeCommand(WriteOnlyCustomChildCommand::class.java).first.assert()
            .contains("${SecretChild::class.java.name}#role")

        // Type-parameter KType passes through KotlinArguments.unstarred unchanged; non-container field gives null.
        val typeParam = BoxPage::class.memberProperties.single().returnType.arguments.single().type!!
        KotlinArguments.unstarred(typeParam).assert().isEqualTo(typeParam)
        val reading = StateJson.mapper._deserializationContext()
        val holderType = StateJson.mapper.constructType(StringFieldHolder::class.java)
        val rawField = JacksonReads.reading(StateJson.mapper, holderType).findProperties().single().field
        AnySetterValues.anyValueTypeOf(reading, rawField).assert().isNull()

        // Value-class @JsonCreator inputs in nullIn, generic @JsonCreator factories, converters, and write-only shapes.
        asked(SheetOfCreatorCells::class.java).assert().contains(".rows (")
        asked(SheetOfCreatorText::class.java).assert().isEmpty()
        asked(SheetOfAnnotatedCtorCells::class.java).assert().contains(".rows (")
        asked(WithMadeNullablePage::class.java).assert().contains(".items (")
        asked(WithMadeNonNullPage::class.java).assert().isEmpty()
        asked(WithStarMadePage::class.java).assert().contains(".items (")
        asked(SheetOfTwoCreators::class.java).assert().isEmpty()
        asked(ConvertedNullableRows::class.java).assert().contains(".items (")
        asked(ConvertedNonNullRows::class.java).assert().isEmpty()
        asked(PropConvertedNullable::class.java).assert().contains(".items (")
        val deepPreserving = probeCommand(DeepPreservingJoin::class.java)
        deepPreserving.first.assert().isEmpty()
        deepPreserving.second.assert().isNotEmpty()
        val shapeErr = runCatching {
            UnsupportedShapes.refuse(
                emptyList(),
                listOf(WriteOnlyOpenCommand::class.java, WholeReadHiddenOptional::class.java),
                emptySet(),
                WrittenModels(),
            )
        }.exceptionOrNull()?.message.orEmpty()
        shapeErr.assert().contains("OpenAnyFiltered", "Optional", "flat")
        UnsupportedShapes.refuse(
            emptyList(),
            listOf(WholeReadHiddenOptional::class.java),
            setOf(
                WholeReadHiddenOptional::class.java.name,
                "${WholeReadHiddenOptional::class.java.name}#maybe",
            ),
            WrittenModels(),
        )
    }

    @JvmInline
    value class CreatorCells(val text: String) {
        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(cells: List<String?>): CreatorCells = CreatorCells(cells.joinToString(","))
        }
    }

    @JvmInline
    value class CreatorText(val cells: List<String?>) {
        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(text: String): CreatorText = CreatorText(listOf(text))
        }
    }

    data class SheetOfCreatorCells(val rows: List<CreatorCells>)
    data class SheetOfCreatorText(val rows: List<CreatorText>)
    data class SheetOfAnnotatedCtorCells(val rows: List<AnnotatedCtorCells>)

    @JvmInline
    value class AnnotatedCtorCells @JsonCreator constructor(val cells: List<String?>)

    @JvmInline
    value class MadePage<T>(val page: BoxPage<T>) {
        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun <T> of(page: BoxPage<T>): MadePage<T> = MadePage(page)
        }
    }
    data class WithMadeNullablePage(val pages: List<MadePage<String?>>)
    data class WithMadeNonNullPage(val pages: List<MadePage<String>>)
    data class WithStarMadePage(val pages: List<MadePage<*>>)
    data class SheetOfTwoCreators(val rows: List<TwoCreators>)

    @JvmInline
    value class TwoCreators(val raw: String) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun a(raw: String): TwoCreators = TwoCreators(raw)

            @JvmStatic
            @JsonCreator
            fun b(raw: Int): TwoCreators = TwoCreators("$raw")
        }
    }

    class NullablePageToRows : StdConverter<BoxPage<String?>, ConvertedNullableRows>() {
        override fun convert(value: BoxPage<String?>): ConvertedNullableRows = ConvertedNullableRows(value.items)
    }

    @JsonDeserialize(converter = NullablePageToRows::class)
    data class ConvertedNullableRows(val items: List<String?>)
    class NonNullPageToRows : StdConverter<BoxPage<String>, ConvertedNonNullRows>() {
        override fun convert(value: BoxPage<String>): ConvertedNonNullRows = ConvertedNonNullRows(value.items)
    }

    @JsonDeserialize(converter = NonNullPageToRows::class)
    data class ConvertedNonNullRows(val items: List<String>)

    class PropPageToStrings : StdConverter<BoxPage<String?>, List<String?>>() {
        override fun convert(value: BoxPage<String?>): List<String?> = value.items
    }

    data class PropConvertedNullable(
        @param:JsonDeserialize(converter = PropPageToStrings::class)
        val items: List<String?>,
    )

    data class MiddlePreservingParty(
        @param:JsonDeserialize(using = PreservingPartyReader::class)
        val party: Party,
    )

    class MiddlePreservingReader : ValueDeserializer<MiddlePreservingParty>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): MiddlePreservingParty =
            MiddlePreservingParty(Party("x", Role.BUYER))
    }

    data class DeepPreservingJoin(
        @param:JsonDeserialize(using = MiddlePreservingReader::class)
        val middle: MiddlePreservingParty,
    )

    class OpenAnyReader : ValueDeserializer<OpenAnyFiltered>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): OpenAnyFiltered = OpenAnyFiltered()
    }

    data class WriteOnlyOpenCommand(
        val id: String,
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        @param:JsonDeserialize(using = OpenAnyReader::class)
        val extra: OpenAnyFiltered,
    )

    class WholeReadHiddenReader : ValueDeserializer<WholeReadHiddenOptional>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): WholeReadHiddenOptional =
            WholeReadHiddenOptional("1", Optional.empty(), Party("x"))
    }

    @JsonDeserialize(using = WholeReadHiddenReader::class)
    data class WholeReadHiddenOptional(
        val id: String,
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        val maybe: Optional<String> = Optional.empty(),
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        @param:JsonUnwrapped
        val flat: Party = Party("x"),
    )
}
