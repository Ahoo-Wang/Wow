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
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.probe.NullContents
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.exc.InvalidNullException
import tools.jackson.databind.util.StdConverter
import java.io.File

/**
 * The containers whose nested `null` their class allows and Wow's JSON refuses to read back, which a build refuses, and
 * those that look alike and read back, which it does not: each row asks the build and the reader the same value.
 */
class NullContentsTest {
    @TempDir
    lateinit var directory: File

    data class PlainState(val id: String)

    data class Page<T>(val items: List<T>)

    data class ListOfLists(val rows: List<List<String?>>)
    data class SetOfLists(val rows: Set<List<String?>>)
    class ArrayOfLists(val rows: Array<List<String?>>)
    data class MapOfLists(val rows: Map<String, List<String?>>)
    data class MapOfMaps(val rows: Map<String, Map<String, String?>>)
    data class ListOfMaps(val rows: List<Map<String, String?>>)
    data class NullablePage(val rows: Page<String?>)

    /** A nested one below another object. */
    data class Holder(val inner: List<ListOfLists>)

    data class NullableElements(val rows: List<String?>)
    data class NullableValues(val rows: Map<String, String?>)
    data class NullableInner(val rows: List<List<String?>?>)
    data class PlainPage(val rows: Page<String>)
    data class PlainNested(val rows: List<List<String>>)
    class BodyVar {
        var rows: List<List<String?>> = emptyList()
    }

    @JvmInline
    value class Cells(val all: List<String?>)
    data class CellsHeld(val rows: Cells)
    data class CellsListed(val rows: List<Cells>)

    class RowsReader : ValueDeserializer<List<List<String?>>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): List<List<String?>> =
            ctxt.readTree(p).values().map { row ->
                row.values().map { cell -> if (cell.isNull) null else cell.asString() }
            }
    }

    data class ReadByItsOwn(
        @param:JsonDeserialize(using = RowsReader::class)
        val rows: List<List<String?>>,
    )

    class Fill
    class Look
    class Sheet {
        var held: ListOfLists? = null
    }

    private fun fragment(
        state: Class<*> = PlainState::class.java,
        event: Class<*>? = null,
        command: Class<*>? = null,
        request: Class<*>? = null,
        response: Class<*>? = null,
    ) = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "stock",
                        state = StateManifest(schemaRef(state.name)),
                        commands = listOfNotNull(command).map { CommandManifest("Do", schema = schemaRef(it.name)) },
                        events = listOfNotNull(event).map { EventManifest("Done", schema = schemaRef(it.name)) },
                    ),
                ),
                routes = if (request == null && response == null) {
                    emptyList()
                } else {
                    listOf(
                        ServiceRouteManifest(
                            name = "show",
                            route = RouteManifest("POST", "/show"),
                            request = request?.let { mapOf("\$ref" to schemaRef(it.name)) },
                            response = response?.let { mapOf("\$ref" to schemaRef(it.name)) },
                        ),
                    )
                },
            ),
        ),
    )

    private fun build(fragment: Manifest, overrides: Map<String, String> = emptyMap()) {
        val input = File(directory, "fragment.json").also { ManifestJson.write(fragment, it) }
        ManifestTools.completeFragment(input, File(directory, "completed.json"), overrides)
    }

    private fun refusal(fragment: Manifest, overrides: Map<String, String> = emptyMap()): String =
        assertThrows<IllegalStateException> { build(fragment, overrides) }.message.orEmpty()

    /** Whether Wow's JSON reads back what it writes of [value], by the mapper of a state and that of a request. */
    private fun readsBack(value: Any): Boolean = listOf(StateJson.mapper, WowJson.mapper).map { mapper ->
        try {
            mapper.readValue(mapper.writeValueAsString(value), value.javaClass)
            true
        } catch (_: InvalidNullException) {
            false
        }
    }.distinct().single()

    @Test
    fun `a nested container whose null its reader refuses should be refused in a state, an event, a command and a request`() {
        listOf(
            ListOfLists(listOf(listOf(null))) to ".rows (",
            SetOfLists(setOf(listOf(null))) to ".rows (",
            ArrayOfLists(arrayOf(listOf(null))) to ".rows (",
            MapOfLists(mapOf("k" to listOf(null))) to ".rows (",
            MapOfMaps(mapOf("k" to mapOf("l" to null))) to ".rows (",
            ListOfMaps(listOf(mapOf("l" to null))) to ".rows (",
            NullablePage(Page(listOf(null))) to ".rows.items (",
            Holder(listOf(ListOfLists(listOf(listOf(null))))) to ".inner[].rows (",
        ).forEach { (value, place) ->
            val type = value.javaClass
            readsBack(value).assert().describedAs(type.simpleName).isFalse()
            listOf(fragment(state = type), fragment(event = type), fragment(command = type), fragment(request = type))
                .forEach { fragment ->
                    refusal(fragment).assert().describedAs(type.simpleName).contains(
                        "Containers that may hold a null Wow's JSON does not read back",
                        type.name + place,
                    )
                }
        }
    }

    @Test
    fun `a container whose null reads back should be accepted`() {
        listOf(
            NullableElements(listOf(null)),
            NullableValues(mapOf("k" to null)),
            NullableInner(listOf(null, listOf(null))),
            PlainPage(Page(listOf("a"))),
            PlainNested(listOf(listOf("a"))),
            BodyVar().apply { rows = listOf(listOf(null)) },
            CellsHeld(Cells(listOf(null))),
        ).forEach { value ->
            val type = value.javaClass
            readsBack(value).assert().describedAs(type.simpleName).isTrue()
            build(fragment(state = type))
            build(fragment(event = type))
            build(fragment(command = type))
        }
    }

    data class ComputedNested(val id: String) {
        val rows: List<List<String?>> get() = listOf(listOf(null))
    }

    data class WriteOnlyCustomRows(
        val id: String,
        @param:com.fasterxml.jackson.annotation.JsonProperty(
            access = com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY,
        )
        @param:JsonDeserialize(using = RowsReader::class)
        val rows: List<List<String?>> = emptyList(),
    )

    data class ListOfOptionalLists(val rows: List<java.util.Optional<List<String?>>>)

    class PrivateCtorBean private constructor(val id: String)

    data class WithPrivateCtor(val item: PrivateCtorBean)

    class CustomItemSerializer : tools.jackson.databind.ValueSerializer<CustomItem>() {
        override fun serialize(
            value: CustomItem,
            gen: tools.jackson.core.JsonGenerator,
            ctxt: tools.jackson.databind.SerializationContext,
        ) {
            gen.writeString(value.id)
        }
    }

    @tools.jackson.databind.annotation.JsonSerialize(using = CustomItemSerializer::class)
    data class CustomItem(val id: String)

    data class ListOfCustomItems(val items: List<CustomItem>)

    data class MapOfScalars(val counts: Map<String, Int>, val label: String)

    @Test
    fun `computed, non-readable, scalar-map, custom-serialized, and reference containers should be handled accurately`() {
        build(fragment(event = ComputedNested::class.java))
        build(fragment(command = WriteOnlyCustomRows::class.java))
        build(fragment(event = MapOfScalars::class.java))
        NullContents.refuse(listOf(WithPrivateCtor::class.java, ListOfCustomItems::class.java), emptyList())
        asked(ListOfOptionalLists::class.java).assert().contains("${ListOfOptionalLists::class.java.name}.rows (")
    }

    /** What the check alone says of [type], stored and received alike; empty where it accepts it. */
    private fun asked(type: Class<*>): String {
        val stored = runCatching { NullContents.refuse(listOf(type), emptyList()) }.exceptionOrNull()
        val received = runCatching { NullContents.refuse(emptyList(), listOf(type)) }.exceptionOrNull()
        received?.message.assert().describedAs(type.simpleName).isEqualTo(stored?.message)
        listOfNotNull(stored).forEach { it.assert().isInstanceOf(IllegalStateException::class.java) }
        return stored?.message.orEmpty()
    }

    class PageWriter : ValueSerializer<Page<String?>>() {
        override fun serialize(value: Page<String?>, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartObject()
            gen.writeName("items")
            gen.writeStartArray()
            value.items.forEach { item -> if (item == null) gen.writeNull() else gen.writeString(item) }
            gen.writeEndArray()
            gen.writeEndObject()
        }
    }

    data class WrittenPage(@get:JsonSerialize(using = PageWriter::class) val page: Page<String?>)

    class GridWriter : ValueSerializer<Grid>() {
        override fun serialize(value: Grid, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartObject()
            gen.writeName("rows")
            gen.writeStartArray()
            value.rows.forEach { row ->
                gen.writeStartArray()
                row.forEach { cell -> if (cell == null) gen.writeNull() else gen.writeString(cell) }
                gen.writeEndArray()
            }
            gen.writeEndArray()
            gen.writeEndObject()
        }
    }

    @JsonSerialize(using = GridWriter::class)
    class Grid(val rows: List<List<String?>>)
    data class HoldsGrid(val grids: List<Grid>)

    @Test
    fun `a container behind a writer of its own should be refused by its default reader`() {
        readsBack(WrittenPage(Page(listOf(null)))).assert().isFalse()
        asked(WrittenPage::class.java).assert().contains("${WrittenPage::class.java.name}.page.items (")
        readsBack(Grid(listOf(listOf(null)))).assert().isFalse()
        asked(Grid::class.java).assert().contains("${Grid::class.java.name}.rows (")
        asked(HoldsGrid::class.java).assert().contains("${HoldsGrid::class.java.name}.grids[].rows (")
    }

    class PagesTaker {
        @Suppress("UnusedParameter")
        @JsonAnySetter
        fun put(key: String, value: Page<String?>) = Unit
    }

    class PlainPagesTaker {
        @Suppress("UnusedParameter")
        @JsonAnySetter
        fun put(key: String, value: Page<String>) = Unit
    }

    class PagesHeld {
        @JsonAnySetter
        val pages: MutableMap<String, Page<String?>> = linkedMapOf()
    }

    @Test
    fun `the Kotlin type an any-setter takes should tell whether its entries hold null`() {
        asked(PagesTaker::class.java).assert().contains("${PagesTaker::class.java.name}{}.items (")
        asked(PagesHeld::class.java).assert().contains("{}.items (")
        asked(PlainPagesTaker::class.java).assert().isEmpty()
    }

    data class StarRows(val rows: List<List<*>>)
    data class StarPage(val rows: Page<*>)
    data class StarList(val rows: List<*>)

    @Test
    fun `a star should be taken for the bound of its parameter, which takes null`() {
        readsBack(StarRows(listOf(listOf(null)))).assert().isFalse()
        asked(StarRows::class.java).assert().contains("${StarRows::class.java.name}.rows (")
        readsBack(StarPage(Page(listOf(null)))).assert().isFalse()
        asked(StarPage::class.java).assert().contains("${StarPage::class.java.name}.rows.items (")
        readsBack(StarList(listOf(null))).assert().isTrue()
        asked(StarList::class.java).assert().isEmpty()
    }

    /** Its type arguments grow at each level, which only a type id lets Jackson read at all. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Growing<T>
    class Grown<T>(val value: T, val next: Growing<List<T>>?) : Growing<T>
    data class HoldsGrowing(val growing: Growing<String>)

    @Test
    fun `a type whose arguments grow should end the look`() {
        asked(HoldsGrowing::class.java).assert().isEmpty()
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Shape
    data class Rowed(val rows: List<List<String?>>) : Shape
    data class HoldsShape(val shape: Shape)

    class Delegated
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val held: ListOfLists)

    class CountRows : StdConverter<ListOfLists, Counted>() {
        override fun convert(value: ListOfLists): Counted = Counted(value.rows.size)
    }

    @JsonDeserialize(converter = CountRows::class)
    class Counted(val count: Int)

    class Flattened(val id: String) {
        @field:JsonUnwrapped
        var sheet: ListOfLists? = null
    }

    @JvmInline
    value class CreatedRows(val rows: ListOfLists) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(rows: ListOfLists): CreatedRows = CreatedRows(rows)
        }
    }

    class ValueConverter : StdConverter<ListOfLists, ConvertedValue>() {
        override fun convert(value: ListOfLists): ConvertedValue = ConvertedValue(value.rows.size)
    }

    @JsonDeserialize(converter = ValueConverter::class)
    @JvmInline
    value class ConvertedValue(val count: Int)

    data class WithIterable(val items: Iterable<ListOfLists>)

    class PropertyConverted(
        @param:JsonDeserialize(converter = CountRows::class)
        val counted: Counted,
    )

    @JsonDeserialize(builder = BuiltRows.Builder::class)
    class BuiltRows private constructor(val rows: ListOfLists) {
        class Builder {
            var rows: ListOfLists = ListOfLists(emptyList())
            fun build(): BuiltRows = BuiltRows(rows)
        }
    }

    class SetterFunctionHolder {
        var captured: ListOfLists? = null

        @com.fasterxml.jackson.annotation.JsonProperty("rows")
        fun acceptRows(value: ListOfLists) {
            captured = value
        }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed class OpenOrConcreteShape
    data class ConcreteBranch(val rows: ListOfLists) : OpenOrConcreteShape()
    data class HoldsExternal(
        val kind: String,
        @param:JsonTypeInfo(
            use = JsonTypeInfo.Id.NAME,
            include = JsonTypeInfo.As.EXTERNAL_PROPERTY,
            property = "kind",
        )
        val shape: OpenOrConcreteShape,
    )

    @JvmInline
    value class MultiCreatorValue(val id: String) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun first(id: String): MultiCreatorValue = MultiCreatorValue(id)

            @JvmStatic
            @JsonCreator
            fun second(id: Int): MultiCreatorValue = MultiCreatorValue(id.toString())
        }
    }

    class ArrayDelegated
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(val items: List<ListOfLists>)

    class ScalarDelegated
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(val text: String)

    interface UnreadableInterface

    class CustomAnySetterHolder {
        @Suppress("UnusedParameter")
        @JsonAnySetter
        @JsonDeserialize(using = RowsReader::class)
        fun put(key: String, value: List<List<String?>>) = Unit
    }

    data class PrimitiveArrayHolder(val bytes: ByteArray)
    data class BoundedPage<T : Number>(val items: List<T>)
    data class StarBounded(val page: BoundedPage<*>)

    @Test
    fun `each way a reader goes on from a class should be followed`() {
        asked(HoldsShape::class.java).assert().contains("${HoldsShape::class.java.name}.shape<Rowed>.rows (")
        asked(Delegated::class.java).assert().contains("${Delegated::class.java.name}.rows (")
        asked(ArrayDelegated::class.java).assert().contains("${ArrayDelegated::class.java.name}[].rows (")
        asked(ScalarDelegated::class.java).assert().isEmpty()
        asked(UnreadableInterface::class.java).assert().isEmpty()
        asked(MultiCreatorValue::class.java).assert().isEmpty()
        asked(CustomAnySetterHolder::class.java).assert().isEmpty()
        asked(PrimitiveArrayHolder::class.java).assert().isEmpty()
        asked(StarBounded::class.java).assert().isEmpty()
        asked(Counted::class.java).assert().contains("${Counted::class.java.name}.rows (")
        asked(Flattened::class.java).assert().contains("${Flattened::class.java.name}.sheet.rows (")
        asked(CreatedRows::class.java).assert().contains("${CreatedRows::class.java.name}.rows (")
        asked(ConvertedValue::class.java).assert().contains("${ConvertedValue::class.java.name}.rows (")
        asked(WithIterable::class.java).assert().contains("${WithIterable::class.java.name}.items[].rows (")
        asked(PropertyConverted::class.java).assert().contains("${PropertyConverted::class.java.name}.counted.rows (")
        asked(BuiltRows::class.java).assert().contains("${BuiltRows::class.java.name}.rows.rows (")
        asked(SetterFunctionHolder::class.java).assert()
            .contains("${SetterFunctionHolder::class.java.name}.rows.rows (")
        asked(HoldsExternal::class.java).assert().contains(".rows.rows (")
    }

    @Test
    fun `a value class in a container should be refused where its reader refuses, and only there`() {
        // Jackson gives the list's answer to the reader of what each element holds.
        readsBack(CellsListed(listOf(Cells(listOf(null))))).assert().isFalse()
        refusal(fragment(event = CellsListed::class.java)).assert().contains("${CellsListed::class.java.name}.rows (")
    }

    class RowsMapWriter : tools.jackson.databind.ValueSerializer<Map<String, List<String?>>>() {
        override fun serialize(
            value: Map<String, List<String?>>,
            gen: tools.jackson.core.JsonGenerator,
            ctxt: tools.jackson.databind.SerializationContext,
        ) {
            gen.writeStartObject()
            value.forEach { (key, list) ->
                gen.writeName(key)
                gen.writeStartArray()
                list.forEach { cell -> if (cell == null) gen.writeNull() else gen.writeString(cell) }
                gen.writeEndArray()
            }
            gen.writeEndObject()
        }
    }

    data class CustomWriterDefaultReader(
        @get:tools.jackson.databind.annotation.JsonSerialize(using = RowsMapWriter::class)
        val rows: Map<String, List<String?>>,
    )

    class OpenRoutePayload {
        private val entries: MutableMap<String, ListOfLists> = linkedMapOf()

        @com.fasterxml.jackson.annotation.JsonAnySetter
        fun put(key: String, value: ListOfLists) {
            entries[key] = value
        }

        @com.fasterxml.jackson.annotation.JsonAnyGetter
        fun all(): Map<String, ListOfLists> = entries
    }

    class SetterOnlyRoutePayload {
        @Suppress("UnusedParameter")
        @com.fasterxml.jackson.annotation.JsonAnySetter
        fun put(key: String, value: ListOfLists) = Unit
    }

    @Test
    fun `a custom writer with default reader and typed any-setter route requests should be refused`() {
        val mapSchema = """{"type":"object","additionalProperties":{"type":"array","items":{"type":["string","null"]}}}"""
        readsBack(CustomWriterDefaultReader(mapOf("a" to listOf(null)))).assert().isFalse()
        refusal(
            fragment(event = CustomWriterDefaultReader::class.java),
            mapOf("${CustomWriterDefaultReader::class.java.name}#rows" to mapSchema),
        ).assert().contains("${CustomWriterDefaultReader::class.java.name}.rows (")

        refusal(fragment(request = OpenRoutePayload::class.java)).assert()
            .contains("${OpenRoutePayload::class.java.name}{}.rows (")
        refusal(fragment(request = SetterOnlyRoutePayload::class.java)).assert()
            .contains("${SetterOnlyRoutePayload::class.java.name}{}.rows (")
        build(fragment(response = OpenRoutePayload::class.java))
        build(fragment(response = SetterOnlyRoutePayload::class.java))
    }

    @Test
    fun `a route's response, which no node reads, should be accepted`() {
        build(fragment(response = ListOfLists::class.java))
    }

    @Test
    fun `a declared schema should excuse none, and a reader of the property's own should`() {
        val rows = """{"type":"array","items":{"type":"array","items":{"type":["string","null"]}}}"""
        refusal(fragment(event = ListOfLists::class.java), mapOf("${ListOfLists::class.java.name}#rows" to rows))
            .assert().contains("No schema override lets it through")
        readsBack(ReadByItsOwn(listOf(listOf(null)))).assert().isTrue()
        build(fragment(event = ReadByItsOwn::class.java), mapOf("${ReadByItsOwn::class.java.name}#rows" to rows))
    }

    /** What the build keeps out of a log: the kernel writes such an event, and no node replays it. */
    @Test
    fun `an event and a snapshot holding such a null should not be read again`() {
        val model = aggregate<Sheet>("shop", "sheet") {
            initial { Sheet() }
            decide<Fill>(Creation.ALLOWED) { _, _ -> Decision.events(ListOfLists(listOf(listOf(null)))) }
            decide<Look> { _, _ -> Decision.NoOp }
            evolve<ListOfLists> { held = it }
        }
        val kernel = Kernel(InMemoryEventLog(partitions = 1))
        val ref = model.type.ref("t", "s-1")
        runBlocking {
            val committed = kernel.execute(model, Command("c-1", "r-1", ref, Fill())) as CommandOutcome.Committed
            committed.stream.events.single().body.assert().isEqualTo("""{"rows":[[null]]}""")
            val replay = runCatching { kernel.execute(model, Command("c-2", "r-2", ref, Look())) }.exceptionOrNull()
            generateSequence(replay) { it.cause }.any { it is InvalidNullException }.assert()
                .describedAs("the replay fails on the null: $replay").isTrue()
            val codec = EventCodec()
            assertThrows<JacksonException> { codec.decodeState(model, codec.stateText(committed.state)) }
        }
    }
}
