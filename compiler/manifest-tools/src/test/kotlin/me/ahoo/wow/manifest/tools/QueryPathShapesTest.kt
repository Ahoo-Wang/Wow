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

import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import com.tschuchort.compiletesting.configureKsp
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.compiler.model.ModelSymbolProcessorProvider
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.codegen.StateFields
import me.ahoo.wow.manifest.tools.compat.SchemaReferences
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.io.File
import java.net.URLClassLoader

/**
 * Where a state's query paths continue, as one table: each row a state holding one shape,
 * run through the real model processor and then the Manifest's generation, with the constants the compiler's
 * `<State>Properties` holds and why. A path continues only into a class the compiler can tell Jackson writes as a plain
 * bean (its kind, its supertypes, the annotations on it, a supertype or a member, bundled or not), else it ends at the
 * property, which keeps its own constant; a member whose annotations change how its value is written ends its path
 * too, and one they hide or rename as the compiler cannot tell has none. Every constant names a path of the state's
 * schema: what the compiler cannot tell costs constants, never the build. A row of an issue names it; the rows of
 * #7940, #7871 and #7851 fail before the rule. A row the generation refuses for its own reason ([Row.refusal]) is
 * compiled alone, its constants checked and the refusal named: a state that holds a write-only value among them, which
 * a snapshot would not give back (#9143). A member Wow's JSON leaves out is a `val` (a Java one final, its setter
 * assigning nothing): a `var` it does not write and read back is in no snapshot, which the build refuses (#9181).
 */
@OptIn(ExperimentalCompilerApi::class)
class QueryPathShapesTest {
    /**
     * A state class, [state], declared in [source] with the types it holds (the state's body holds `ON_SOURCING`, where
     * its sourcing function goes), or in Java, [java], the paths of its constants, [constants], and [why] they are
     * those; [issue] the issue it is the case of. [absent] are paths the state's schema does not hold, which no constant
     * names. [refusal] is part of the generation's failure for a shape it refuses, compiled alone.
     */
    private data class Row(
        val state: String,
        val source: String,
        val constants: List<String>,
        val why: String,
        val issue: Int? = null,
        val refusal: String? = null,
        val absent: List<String> = emptyList(),
        val java: String? = null,
    ) {
        val name: String = "${issue?.let { "#$it " }.orEmpty()}$state: $why"
    }

    /** A compiled source: the classes as compiled, [loader], and the fragment the processor wrote. */
    private class Compiled(val loader: ClassLoader, val fragment: File) {
        /** The paths of the constants of [state]'s `<State>Properties`. */
        fun constants(state: String): List<String> {
            val type = loader.loadClass("sample.${state}Properties")
            val instance = type.getField("INSTANCE").get(null)
            return type.declaredFields.filter { it.type.name == QUERY_FIELD }.map { field ->
                field.isAccessible = true
                field.type.getMethod("getPath").invoke(field.get(instance)) as String
            }
        }

        /** The fragment as `ManifestTools.completeFragment` completes it with [OVERRIDES], before its query check. */
        fun complete(): Manifest {
            val completed = SchemaIntrospector(loader, OVERRIDES).complete(ManifestJson.read(fragment))
            SchemaReferences.check(completed, fragment.name)
            return completed
        }
    }

    @TestFactory
    fun `each shape's constants are the paths the table says, every one held by the state's schema`(): List<DynamicTest> {
        val generated = ROWS.filter { it.refusal == null }
        val compiled = compile(generated)
        val completed = compiled.complete()
        return generated.map { row ->
            DynamicTest.dynamicTest(row.name) {
                val constants = compiled.constants(row.state)
                constants.assert().describedAs(row.name).containsExactlyInAnyOrderElementsOf(row.constants)
                val stateKey = completed.defs.entries
                    .first { (_, v) -> (v as? Map<*, *>)?.get(CLASS_KEYWORD) == "sample.${row.state}" }.key
                val paths = StateFields.of(Manifest.schemaRef(stateKey), completed.defs).map { it.path }
                paths.assert().describedAs("${row.name}: the paths of its schema").containsAll(constants)
                if (row.absent.isNotEmpty()) {
                    paths.assert().describedAs("${row.name}: paths Jackson does not write")
                        .doesNotContainAnyElementsOf(row.absent)
                }
            }
        } + ROWS.filter { it.refusal != null }.map { row ->
            DynamicTest.dynamicTest(row.name) {
                val alone = compile(listOf(row))
                alone.constants(row.state).assert().describedAs(row.name)
                    .containsExactlyInAnyOrderElementsOf(row.constants)
                assertThrownBy<IllegalStateException> { alone.complete() }.hasMessageContaining(row.refusal)
            }
        }
    }

    private fun compile(rows: List<Row>): Compiled {
        val compilation = KotlinCompilation().apply {
            inheritClassPath = true
            sources = listOf(SourceFile.kotlin("Shapes.kt", source(rows)), SourceFile.kotlin("Later.kt", LATER)) +
                rows.mapNotNull { row -> row.java?.let { SourceFile.java("${row.state}.java", it.trimIndent()) } }
            configureKsp {
                symbolProcessorProviders += ModelSymbolProcessorProvider()
                processorOptions["wow.model"] = "generate"
                // As the Gradle plugin passes them: wow { queryLeaves } and the keys of wow { schemaOverrides }.
                processorOptions["wow.query.leaves"] = (QUERY_LEAVES + OVERRIDES.keys).sorted().joinToString(",")
            }
            jvmTarget = "21"
        }
        val result = compilation.compile()
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val fragment = compilation.workingDir.walkTopDown()
            .single { it.isFile && it.extension == "json" && "/${Manifest.FRAGMENT_DIRECTORY}/" in it.invariantSeparatorsPath }
        val loader = URLClassLoader(arrayOf(result.outputDirectory.toURI().toURL()), javaClass.classLoader)
        return Compiled(loader, fragment)
    }

    /** One context with an aggregate of each row's state, created by a command of its own. */
    private fun source(rows: List<Row>): String = buildString {
        appendLine(HEADER)
        rows.forEach { row ->
            val state = row.state
            appendLine()
            appendLine("@CreateAggregate data class ${state}Do(val n: Int)")
            appendLine("data class ${state}Done(val n: Int)")
            appendLine("@AggregateRoot class ${state}Root(private val state: $state) {")
            appendLine("    fun onCommand(command: ${state}Do): ${state}Done = ${state}Done(command.n)")
            appendLine("}")
            appendLine(row.source.trimIndent().replace(ON_SOURCING, "fun onSourcing(event: ${state}Done) = Unit"))
        }
    }

    // The table is one list, read in one place.
    @Suppress("LargeClass")
    private companion object {
        const val QUERY_FIELD = "me.ahoo.wow.api.query.QueryField"
        const val ON_SOURCING = "ON_SOURCING"

        /** The generation's own refusal of a value a `@JsonFormat` writes as an array, its schema an object's. */
        const val ARRAY_FORMAT = "@JsonFormat(shape = ARRAY) writes it as an array, which its schema describes as an object"

        /** `wow { queryLeaves }` of the module. */
        val QUERY_LEAVES = setOf(
            "sample.LeafNamed",
            "sample.LeafListLines",
            "sample.LeafPropertyState#item",
            // Keys as a refused constant's remedy prints them: a property's declared name.
            "sample.LeafKeyState#isPrimary",
            "sample.LeafKeyState#URL",
        )

        /** `wow { schemaOverrides }` of the module, whose keys are query leaves too. */
        val OVERRIDES = mapOf(
            "sample.ValueMoney" to """{"type":"string"}""",
            "sample.DeclaredKeyed" to """{"type":"object"}""",
        )

        /** An annotation of Jackson's package that Jackson 3.1 does not have, as a later Jackson may add one. */
        val LATER = """
            package com.fasterxml.jackson.annotation

            @Target(AnnotationTarget.CLASS, AnnotationTarget.ANNOTATION_CLASS, AnnotationTarget.PROPERTY)
            @Retention(AnnotationRetention.RUNTIME)
            annotation class JsonLater
        """.trimIndent()

        val HEADER = """
            package sample

            import com.fasterxml.jackson.annotation.*
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.BoundedContext
            import me.ahoo.wow.api.annotation.CreateAggregate
            import tools.jackson.databind.JsonNode
            import tools.jackson.databind.PropertyNamingStrategies
            import tools.jackson.databind.annotation.JsonNaming
            import tools.jackson.databind.annotation.JsonSerialize
            import tools.jackson.databind.node.ArrayNode
            import tools.jackson.databind.node.JsonNodeFactory
            import tools.jackson.databind.node.ObjectNode
            import tools.jackson.databind.node.StringNode
            import tools.jackson.databind.ser.std.ToStringSerializer

            @BoundedContext(name = "shapes")
            object ShapesContext
        """.trimIndent()

        val ROWS: List<Row> = listOf(
            // Its kind.
            Row(
                "PlainBeanState",
                """
                class PlainBeanItem(val code: String)
                class PlainBeanState(val id: String) { var item: PlainBeanItem = PlainBeanItem(""); ON_SOURCING }
                """,
                listOf("state.id", "state.item", "state.item.code"),
                "a class of the application with no annotation is a plain bean",
            ),
            Row(
                "PlainInterfaceState",
                """
                @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
                @JsonSubTypes(JsonSubTypes.Type(PlainInterfaceLabel::class, name = "label"))
                interface PlainInterfaceCoded { val code: String }
                data class PlainInterfaceLabel(override val code: String) : PlainInterfaceCoded
                class PlainInterfaceState(val id: String) { var item: PlainInterfaceCoded? = null; ON_SOURCING }
                """,
                listOf("state.id", "state.item", "state.item.code"),
                "a plain interface, its one subtype listed, is a bean of the properties its getters give",
            ),
            Row(
                "AbstractClassState",
                """
                abstract class AbstractClassBase { abstract val code: String }
                class AbstractClassState(val id: String) { var item: AbstractClassBase? = null; ON_SOURCING }
                """,
                listOf("state.id", "state.item"),
                "an abstract class is a leaf: what it holds is a subclass the compiler does not know",
                refusal = "sample.AbstractClassBase, an abstract class with no type id",
            ),
            Row(
                "SealedState",
                """
                @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
                sealed interface SealedShape {
                    data class Round(val radius: Int) : SealedShape
                    data class Box(val side: Int) : SealedShape
                }
                class SealedState(val id: String) { var shape: SealedShape? = null; ON_SOURCING }
                """,
                listOf("state.id", "state.shape"),
                "a sealed interface is a leaf: its subclasses' alternatives",
            ),
            Row(
                "EnumState",
                """
                enum class EnumLevel { LOW, HIGH }
                class EnumState(val id: String) { var level: EnumLevel = EnumLevel.LOW; ON_SOURCING }
                """,
                listOf("state.id", "state.level"),
                "an enumeration is a leaf, written as its name",
            ),
            Row(
                "ListsTwoState",
                """
                @JsonSubTypes(JsonSubTypes.Type(ListsTwoA::class), JsonSubTypes.Type(ListsTwoB::class))
                open class ListsTwoBase(val code: String)
                class ListsTwoA(code: String, val a: Int) : ListsTwoBase(code); class ListsTwoB(code: String, val b: Int) : ListsTwoBase(code)
                class ListsTwoState(val id: String) { var item: ListsTwoBase? = null; ON_SOURCING }
                """,
                listOf("state.id", "state.item"),
                "a class listing two subtypes is a leaf: the generator describes their alternatives (#7869)",
                refusal = "Generated schemas disagree with what Wow's JSON writes",
            ),
            // Its supertypes.
            Row(
                "MapClassState",
                """
                class MapClassTags : HashMap<String, String>() { val extra: String = "" }
                class MapClassState(val id: String) { var tags: MapClassTags = MapClassTags(); ON_SOURCING }
                """,
                listOf("state.id", "state.tags"),
                "a class extending a map is a leaf, by its supertype, not its package (row 3)",
                issue = 7871,
            ),
            Row(
                "TextClassState",
                """
                class TextClassName(val text: String) : CharSequence by text
                class TextClassState(val id: String) { var name: TextClassName = TextClassName(""); ON_SOURCING }
                """,
                listOf("state.id", "state.name"),
                "a class of text, a CharSequence, is a leaf",
            ),
            Row(
                "NumberClassState",
                """
                class NumberClassCents(val cents: Long) : Number() {
                    override fun toByte(): Byte = cents.toByte()
                    override fun toDouble(): Double = cents.toDouble()
                    override fun toFloat(): Float = cents.toFloat()
                    override fun toInt(): Int = cents.toInt()
                    override fun toLong(): Long = cents
                    override fun toShort(): Short = cents.toShort()
                }
                class NumberClassState(val id: String) { var amount: NumberClassCents = NumberClassCents(0); ON_SOURCING }
                """,
                listOf("state.id", "state.amount"),
                "a class of a number is a leaf",
                refusal = "Jackson does not write sample.NumberClassCents as an object",
            ),
            Row(
                "TreeState",
                """
                typealias TreeRaw = ObjectNode
                class TreeAudience : ObjectNode(JsonNodeFactory.instance)
                class TreeFilter {
                    var audience: ObjectNode = JsonNodeFactory.instance.objectNode()
                    var label: String = ""
                }
                interface TreeContent { val audience: ObjectNode }
                class TreeState(val id: String) : TreeContent {
                    override var audience: ObjectNode = JsonNodeFactory.instance.objectNode()
                        private set
                    var optional: ObjectNode? = null
                    var tags: ArrayNode = JsonNodeFactory.instance.arrayNode()
                    var tree: JsonNode? = null
                    var text: StringNode = JsonNodeFactory.instance.stringNode("")
                    var audiences: List<ObjectNode> = emptyList()
                    var lists: Set<ArrayNode?> = emptySet()
                    var raw: TreeRaw? = null
                    var own: TreeAudience? = null
                    var filter: TreeFilter = TreeFilter()
                    ON_SOURCING
                }
                """,
                listOf(
                    "state.id", "state.audience", "state.optional", "state.tags", "state.tree", "state.text",
                    "state.audiences", "state.lists", "state.raw", "state.own", "state.filter",
                    "state.filter.audience", "state.filter.label",
                ),
                "a Jackson tree is a leaf, held directly, nullable, as an element, aliased, extended or nested",
                issue = 7940,
            ),
            Row(
                "LegacyTreeState",
                """
                class LegacyTreeState(val id: String) {
                    var audience: com.fasterxml.jackson.databind.node.ObjectNode? = null
                    ON_SOURCING
                }
                """,
                listOf("state.id", "state.audience"),
                "a Jackson 2 tree is a leaf, where the generation stops with its own remedy",
                issue = 7940,
                refusal = "com.fasterxml.jackson.databind.node.ObjectNode, a Jackson 2 tree",
            ),
            Row(
                "ListClassState",
                """
                data class ListClassBadge(val code: String)
                class ListClassBadges : ArrayList<ListClassBadge>()
                class ListClassState(val id: String) { var badges: ListClassBadges = ListClassBadges(); ON_SOURCING }
                """,
                listOf("state.id", "state.badges", "state.badges.code"),
                "an application's collection is an array of its elements, a plain bean's",
            ),
            Row(
                "ObjectListState",
                """
                data class ObjectListPage(val code: String)
                @JsonFormat(shape = JsonFormat.Shape.OBJECT)
                class ObjectListPages : ArrayList<ObjectListPage>() { val total: Int get() = size }
                class ObjectListState(val id: String) { var pages: ObjectListPages = ObjectListPages(); ON_SOURCING }
                """,
                listOf("state.id", "state.pages"),
                "a collection whose class has an annotation the compiler does not read, here @JsonFormat, is a leaf",
            ),
            // The annotations on it, a supertype or a member.
            Row(
                "ValueWriterState",
                """
                class ValueMoney(val cents: Long) {
                    @JsonValue fun text(): String = cents.toString()
                    companion object {
                        @JvmStatic
                        @JsonCreator
                        fun of(text: String): ValueMoney = ValueMoney(text.toLong())
                    }
                }
                class ValueWriterState(val id: String) { var money: ValueMoney = ValueMoney(1); ON_SOURCING }
                """,
                listOf("state.id", "state.money"),
                "a class written by its @JsonValue, its schema declared, is a leaf (row 1)",
                issue = 7871,
            ),
            Row(
                "ArrayShapeState",
                """
                @JsonFormat(shape = JsonFormat.Shape.ARRAY)
                class ArrayShapePoint(val x: Int, val y: Int)
                class ArrayShapeState(val id: String) { var point: ArrayShapePoint = ArrayShapePoint(0, 0); ON_SOURCING }
                """,
                listOf("state.id", "state.point"),
                "a class whose @JsonFormat writes it as an array is a leaf",
                refusal = ARRAY_FORMAT,
            ),
            Row(
                "AutoDetectState",
                """
                @JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY)
                class AutoDetectHidden { private val secret: String = ""; val shown: String = "" }
                class AutoDetectState(val id: String) { var item: AutoDetectHidden = AutoDetectHidden(); ON_SOURCING }
                """,
                listOf("state.id", "state.item"),
                "a class whose @JsonAutoDetect changes which members are written is a leaf",
            ),
            Row(
                "WrapperTypeState",
                """
                @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
                class WrapperTypeItem(val code: String)
                class WrapperTypeState(val id: String) { var item: WrapperTypeItem = WrapperTypeItem(""); ON_SOURCING }
                """,
                listOf("state.id", "state.item"),
                "a class whose type id wraps its properties is a leaf",
            ),
            Row(
                "BesideTypeState",
                """
                @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
                class BesideTypeItem(val code: String)
                class BesideTypeState(val id: String) { var item: BesideTypeItem = BesideTypeItem(""); ON_SOURCING }
                """,
                listOf("state.id", "state.item", "state.item.code"),
                "a type id beside the properties keeps a plain bean",
            ),
            Row(
                "DefaultTypeState",
                """
                @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
                class DefaultTypeItem(val code: String)
                class DefaultTypeState(val id: String) { var item: DefaultTypeItem = DefaultTypeItem(""); ON_SOURCING }
                """,
                listOf("state.id", "state.item", "state.item.code"),
                "a type id where Jackson puts it by default, beside the properties, keeps a plain bean",
            ),
            Row(
                "NamingState",
                """
                @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
                class NamingItem(val seenCount: Int)
                class NamingState(val id: String) { var item: NamingItem = NamingItem(0); ON_SOURCING }
                """,
                listOf("state.id", "state.item", "state.item.seen_count"),
                "a class's @JsonNaming is read: a plain bean, its names translated",
            ),
            Row(
                "NeutralState",
                """
                @JsonPropertyOrder("b", "a")
                @JsonInclude(JsonInclude.Include.NON_NULL)
                @JsonClassDescription("ordered")
                class NeutralItem(val a: Int, @JsonPropertyDescription("b") val b: Int?)
                class NeutralState(val id: String) { var item: NeutralItem = NeutralItem(0, null); ON_SOURCING }
                """,
                listOf("state.id", "state.item", "state.item.a", "state.item.b"),
                "an order, an inclusion and a description change no name: a plain bean",
            ),
            Row(
                "NeutralBundleState",
                """
                @Target(AnnotationTarget.CLASS)
                @Retention(AnnotationRetention.RUNTIME)
                @JacksonAnnotationsInside
                @JsonPropertyOrder("b", "a")
                annotation class NeutralBundleOrdered
                @NeutralBundleOrdered
                class NeutralBundleItem(val a: Int, val b: Int)
                class NeutralBundleState(val id: String) { var item: NeutralBundleItem = NeutralBundleItem(0, 0); ON_SOURCING }
                """,
                listOf("state.id", "state.item", "state.item.a", "state.item.b"),
                "a bundle of annotations that change no name keeps a plain bean",
            ),
            Row(
                "BundledShapeState",
                """
                @Target(AnnotationTarget.CLASS)
                @Retention(AnnotationRetention.RUNTIME)
                @JacksonAnnotationsInside
                @JsonFormat(shape = JsonFormat.Shape.ARRAY)
                annotation class BundledShapeArray
                @BundledShapeArray
                class BundledShapePoint(val x: Int, val y: Int)
                class BundledShapeState(val id: String) { var point: BundledShapePoint = BundledShapePoint(0, 0); ON_SOURCING }
                """,
                listOf("state.id", "state.point"),
                "an annotation the compiler does not read is a leaf through a bundle too",
                refusal = ARRAY_FORMAT,
            ),
            Row(
                "BundledUnknownState",
                """
                @Target(AnnotationTarget.CLASS, AnnotationTarget.PROPERTY)
                @Retention(AnnotationRetention.RUNTIME)
                @JacksonAnnotationsInside
                @JsonLater
                annotation class BundledUnknownLater
                @BundledUnknownLater
                class BundledUnknownItem(val code: String)
                class BundledUnknownMember(@BundledUnknownLater val code: String, val name: String)
                class BundledUnknownState(val id: String) {
                    var item: BundledUnknownItem = BundledUnknownItem("")
                    var member: BundledUnknownMember = BundledUnknownMember("", "")
                    ON_SOURCING
                }
                """,
                listOf("state.id", "state.item", "state.member"),
                "a bundle carrying a Jackson annotation the table does not hold is a leaf, on the class or a member",
            ),
            Row(
                "BundledTypesState",
                """
                @Target(AnnotationTarget.CLASS)
                @Retention(AnnotationRetention.RUNTIME)
                @JacksonAnnotationsInside
                @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
                @JsonSubTypes(
                    JsonSubTypes.Type(BundledTypesA::class, name = "a"),
                    JsonSubTypes.Type(BundledTypesB::class, name = "b"),
                )
                annotation class BundledTypesPoly
                @BundledTypesPoly
                interface BundledTypes { val code: String }
                data class BundledTypesA(override val code: String, val a: Int) : BundledTypes
                data class BundledTypesB(override val code: String, val b: Int) : BundledTypes
                class BundledTypesState(val id: String) { var shape: BundledTypes? = null; ON_SOURCING }
                """,
                listOf("state.id", "state.shape"),
                "a type id and subtypes through a bundle are a leaf (row 5)",
                issue = 7871,
            ),
            Row(
                "SupertypeShapeState",
                """
                @JsonFormat(shape = JsonFormat.Shape.ARRAY)
                interface SupertypeShapePointed
                class SupertypeShapePoint(val x: Int, val y: Int) : SupertypeShapePointed
                class SupertypeShapeState(val id: String) {
                    var point: SupertypeShapePoint = SupertypeShapePoint(0, 0)
                    ON_SOURCING
                }
                """,
                listOf("state.id", "state.point"),
                "a supertype's annotation the compiler does not read is a leaf",
                refusal = ARRAY_FORMAT,
            ),
            Row(
                "IncludedState",
                """
                @JsonIncludeProperties("id")
                class IncludedState(val id: String) { val department: String = ""; ON_SOURCING }
                """,
                emptyList(),
                "a state whose @JsonIncludeProperties names what is written has no constant of its own (#7939)",
            ),
            Row(
                "ListedRootState",
                """
                @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
                @JsonSubTypes(
                    JsonSubTypes.Type(ListedRootSub::class, name = "sub"),
                    JsonSubTypes.Type(ListedRootOther::class, name = "other"),
                )
                open class ListedRootState(val id: String) { var note: String = ""; ON_SOURCING }
                class ListedRootSub(id: String) : ListedRootState(id)
                class ListedRootOther(id: String) : ListedRootState(id)
                """,
                emptyList(),
                "a state listing two subtypes has no constant of its own: its schema is their alternatives (row 6)",
                issue = 7871,
            ),
            // The members.
            Row(
                "MemberFormatState",
                """
                class MemberFormatPoint(val x: Int, val y: Int)
                class MemberFormatState(val id: String) {
                    @get:JsonFormat(shape = JsonFormat.Shape.ARRAY)
                    var point: MemberFormatPoint = MemberFormatPoint(0, 0)
                    ON_SOURCING
                }
                """,
                listOf("state.id", "state.point"),
                "a member's @JsonFormat changes how its value is written: its path ends at it",
                refusal = ARRAY_FORMAT,
            ),
            Row(
                "MemberSerializerState",
                """
                class MemberSerializerItem(val code: String)
                class MemberSerializerState(val id: String) {
                    @get:JsonSerialize(using = ToStringSerializer::class)
                    var item: MemberSerializerItem = MemberSerializerItem("")
                    ON_SOURCING
                }
                """,
                listOf("state.id", "state.item"),
                "a member's serializer writes its value: its path ends at it",
                refusal = "Jackson writes sample.MemberSerializerState#item with a serializer of its own",
            ),
            Row(
                "UnwrappedState",
                """
                data class UnwrappedAddress(val city: String)
                class UnwrappedState(val id: String) {
                    @get:JsonUnwrapped
                    var address: UnwrappedAddress = UnwrappedAddress("")
                    ON_SOURCING
                }
                """,
                listOf("state.id"),
                "an unwrapped member has no constant: its properties are written under names of their own (row 2)",
                issue = 7871,
            ),
            Row(
                "MemberTypesState",
                """
                open class MemberTypesBase(val code: String)
                class MemberTypesA(code: String, val a: Int) : MemberTypesBase(code)
                class MemberTypesB(code: String, val b: Int) : MemberTypesBase(code)
                class MemberTypesState(val id: String) {
                    @get:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
                    @get:JsonSubTypes(JsonSubTypes.Type(MemberTypesA::class, name = "a"), JsonSubTypes.Type(MemberTypesB::class, name = "b"))
                    var plain: MemberTypesBase? = null
                    @get:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
                    @get:JsonSubTypes(JsonSubTypes.Type(MemberTypesA::class, name = "a"), JsonSubTypes.Type(MemberTypesB::class, name = "b"))
                    var plains: List<MemberTypesBase> = emptyList()
                    ON_SOURCING
                }
                """,
                listOf("state.id", "state.plain", "state.plains"),
                "a type id and subtypes on the member, or a collection member, end its path (row 4)",
                issue = 7871,
                refusal = "Generated schemas disagree with what Wow's JSON writes",
            ),
            Row(
                "IdentityState",
                """
                @JsonIdentityInfo(generator = ObjectIdGenerators.PropertyGenerator::class, property = "code")
                class IdentityItem(val code: String, val label: String)
                class IdentityState(val id: String) {
                    @get:JsonIdentityReference(alwaysAsId = true) var item: IdentityItem = IdentityItem("", "")
                    ON_SOURCING
                }
                """,
                listOf("state.id", "state.item"),
                "a member written as an id ends its path (#7937)",
                refusal = "object identity",
            ),
            Row(
                "SetterNameState",
                """
                class SetterNameState(val id: String) {
                    @set:JsonProperty("label")
                    var name: String = ""
                    ON_SOURCING
                }
                """,
                listOf("state.id"),
                "a name on the setter renames the property as the compiler does not read: no constant",
            ),
            Row(
                "JvmNameState",
                """
                class JvmNameState(val id: String) {
                    @get:JvmName("fetchCode")
                    val code: String = ""
                    ON_SOURCING
                }
                """,
                listOf("state.id"),
                "a getter Kotlin names apart is a bean name the compiler does not read: no constant (#7852)",
            ),
            Row(
                "IgnoredTypeState",
                """
                @JsonIgnoreType
                class IgnoredTypeSecret(val value: String)
                @JsonIgnoreType(false)
                class IgnoredTypeShown(val value: String)
                class IgnoredTypeState(val id: String) {
                    val secret: IgnoredTypeSecret = IgnoredTypeSecret("")
                    var shown: IgnoredTypeShown = IgnoredTypeShown("")
                    ON_SOURCING
                }
                """,
                listOf("state.id", "state.shown", "state.shown.value"),
                "a property of a type marked @JsonIgnoreType has no constant: Jackson writes none; (false) marks none",
            ),
            Row(
                "AllowGettersState",
                """
                @JsonIgnoreProperties(value = ["seen"], allowGetters = true)
                class AllowGettersState(val id: String) { val seen: Int = 0; ON_SOURCING }
                """,
                listOf("state.id", "state.seen"),
                "a name @JsonIgnoreProperties(allowGetters = true) lists is written by Jackson and has a constant (#7717)",
            ),
            Row(
                "MemberNeutralState",
                """
                data class MemberNeutralAddress(val city: String)
                class MemberNeutralState(val id: String) {
                    @get:JsonUnwrapped(enabled = false)
                    var address: MemberNeutralAddress = MemberNeutralAddress("")
                    @set:JsonSetter(nulls = Nulls.SKIP)
                    var label: String = ""
                    ON_SOURCING
                }
                """,
                listOf("state.id", "state.address", "state.address.city", "state.label"),
                "a disabled @JsonUnwrapped and a @JsonSetter of no name change no written name",
            ),
            // The members' marks Jackson's mappers honour besides Jackson's annotations.
            Row(
                "TransientState",
                """
                class TransientState(val id: String) {
                    @Transient var note: String = ""
                    @JvmField @Transient val cache: String = ""
                    @JvmField var open: String = ""
                    ON_SOURCING
                }
                """,
                listOf("state.id", "state.open"),
                "a transient field has no constant, getter or not; a public field has one",
                absent = listOf("state.cache"),
            ),
            Row(
                "JavaTransientState",
                "",
                listOf("state.id"),
                "Java's transient field is read as Kotlin's @Transient: no constant, getter or not",
                absent = listOf("state.cache"),
                java = """
                package sample;

                public class JavaTransientState {
                    public String id = "";
                    public final transient String cache = "";
                    private final transient String note = "";

                    public String getNote() { return note; }

                    public void onSourcing(JavaTransientStateDone event) { }
                }
                """,
            ),
            Row(
                "BeansTransientState",
                """
                class BeansTransientState(val id: String) {
                    @get:java.beans.Transient val hidden: String = ""
                    @get:java.beans.Transient(false) val shown: String = ""
                    ON_SOURCING
                }
                """,
                listOf("state.id", "state.shown"),
                "an accessor java.beans.Transient marks is ignored as @JsonIgnore is, unless it says false",
                absent = listOf("state.hidden"),
            ),
            Row(
                "SyntheticState",
                """
                class SyntheticState(val id: String) {
                    @get:JvmSynthetic val hidden: String = ""
                    @set:JvmSynthetic var shown: String = ""
                    ON_SOURCING
                }
                """,
                listOf("state.id", "state.shown"),
                "a synthetic getter, which Jackson does not collect, has no constant; a synthetic setter hides none",
                absent = listOf("state.hidden"),
            ),
            Row(
                "ValueClassState",
                """
                @JvmInline
                value class ValueClassSku(val code: String)
                class ValueClassState(val id: String) { var sku: ValueClassSku = ValueClassSku(""); ON_SOURCING }
                """,
                listOf("state.id", "state.sku"),
                "a value class, which the Kotlin module writes as the value it wraps, is a leaf",
                absent = listOf("state.sku.code"),
            ),
            // The supertypes' annotations, in Jackson's order: interfaces before the superclass.
            Row(
                "NamingOrderState",
                """
                @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
                abstract class NamingOrderSnaked
                @JsonNaming(PropertyNamingStrategies.LowerCaseStrategy::class)
                interface NamingOrderLowered
                class NamingOrderState(val id: String) : NamingOrderSnaked(), NamingOrderLowered {
                    var seenCount: Int = 0
                    ON_SOURCING
                }
                """,
                listOf("state.id", "state.seencount"),
                "an interface's @JsonNaming before the superclass's, as Jackson finds it",
                issue = 7851,
            ),
            Row(
                "NamingDepthState",
                """
                @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
                abstract class NamingDepthSnaked
                @JsonNaming(PropertyNamingStrategies.LowerCaseStrategy::class)
                interface NamingDepthLowered
                interface NamingDepthPlain : NamingDepthLowered
                class NamingDepthState(val id: String) : NamingDepthSnaked(), NamingDepthPlain {
                    var seenCount: Int = 0
                    ON_SOURCING
                }
                """,
                listOf("state.id", "state.seencount"),
                "a super-interface's @JsonNaming before the superclass's, interfaces depth first",
                issue = 7851,
            ),
            Row(
                "IgnoreOrderState",
                """
                @JsonIgnoreProperties("seenCount")
                abstract class IgnoreOrderSeen
                @JsonIgnoreProperties("other")
                interface IgnoreOrderOther
                class IgnoreOrderState(val id: String) : IgnoreOrderSeen(), IgnoreOrderOther {
                    var seenCount: Int = 0
                    val other: Int = 0
                    ON_SOURCING
                }
                """,
                listOf("state.id", "state.seenCount"),
                "an interface's @JsonIgnoreProperties before the superclass's",
                issue = 7851,
            ),
            Row(
                "DiamondState",
                """
                @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
                interface DiamondNamed
                interface DiamondLeft : DiamondNamed
                interface DiamondRight : DiamondNamed
                class DiamondState(val id: String) : DiamondLeft, DiamondRight { var seenCount: Int = 0; ON_SOURCING }
                """,
                listOf("state.id", "state.seen_count"),
                "an interface two of the class's interfaces extend is found once, its @JsonNaming the class's",
            ),
            // The module's query leaves.
            Row(
                "LeafClassState",
                """
                class LeafNamed(val code: String)
                class LeafClassState(val id: String) { var item: LeafNamed = LeafNamed(""); ON_SOURCING }
                """,
                listOf("state.id", "state.item"),
                "a class the module names in wow { queryLeaves } is a leaf",
            ),
            Row(
                "LeafListState",
                """
                class LeafListLine(val code: String)
                class LeafListLines : ArrayList<LeafListLine>()
                class LeafListState(val id: String) { var lines: LeafListLines = LeafListLines(); ON_SOURCING }
                """,
                listOf("state.id", "state.lines"),
                "a collection class the module names in wow { queryLeaves } ends the path, its elements' fields too",
            ),
            Row(
                "LeafPropertyState",
                """
                class LeafPropertyItem(val code: String)
                class LeafPropertyState(val id: String) {
                    var item: LeafPropertyItem = LeafPropertyItem("")
                    var other: LeafPropertyItem = LeafPropertyItem("")
                    ON_SOURCING
                }
                """,
                listOf("state.id", "state.item", "state.other", "state.other.code"),
                "a property the module names in wow { queryLeaves } ends its path, the class's other properties not",
            ),
            Row(
                "DeclaredSchemaState",
                """
                @tools.jackson.databind.annotation.JsonDeserialize(`as` = DeclaredLabel::class)
                interface DeclaredKeyed { val code: String }
                data class DeclaredLabel(override val code: String, val more: Int) : DeclaredKeyed
                class DeclaredSchemaState(val id: String) { var keyed: DeclaredKeyed? = null; ON_SOURCING }
                """,
                listOf("state.id", "state.keyed"),
                "a class whose schema the module declares is a leaf (row 7)",
                issue = 7871,
            ),
            Row(
                "WowWrittenState",
                """
                class WowWrittenState(val id: String) {
                    var ref: me.ahoo.wow.api.aggregate.AggregateRef? = null
                    ON_SOURCING
                }
                """,
                listOf("state.id", "state.ref"),
                "a class Wow's JSON writes by a serializer of its own is a leaf",
            ),
            // Where Jackson reads a member's marks and the compiler read none (the review of #7943).
            Row(
                "WriteOnlyState",
                """
                @Target(AnnotationTarget.FIELD, AnnotationTarget.PROPERTY_GETTER, AnnotationTarget.ANNOTATION_CLASS)
                @Retention(AnnotationRetention.RUNTIME)
                @JacksonAnnotationsInside
                @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
                annotation class WriteOnlyMark
                class WriteOnlyState(val id: String) {
                    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) var pinHash: String = ""
                    @get:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) var code: String = ""
                    @WriteOnlyMark var token: String = ""
                    @JsonProperty(access = JsonProperty.Access.READ_ONLY) var shown: String = ""
                    ON_SOURCING
                }
                """,
                // The schema holds a write-only property's path, so only the compiler keeps it out.
                listOf("state.id", "state.shown"),
                "a property Jackson reads and does not write, @JsonProperty(access = WRITE_ONLY) on its field, its " +
                    "getter or in a bundle, has no constant (#7828)",
                refusal = "state (sample.WriteOnlyState): pinHash, ",
            ),
            Row(
                "JavaWriteOnlyState",
                "",
                listOf("state.id", "state.shown"),
                "a Java bean's getter that says WRITE_ONLY leaves its property no constant",
                java = """
                package sample;

                import com.fasterxml.jackson.annotation.JsonProperty;

                public class JavaWriteOnlyState {
                    public String id = "";
                    private String pin = "";
                    private String shown = "";

                    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
                    public String getPin() { return pin; }
                    public void setPin(String pin) { this.pin = pin; }
                    public String getShown() { return shown; }

                    public void onSourcing(JavaWriteOnlyStateDone event) { }
                }
                """,
                refusal = "state (sample.JavaWriteOnlyState): pin, ",
            ),
            Row(
                "CreatorNamedState",
                """
                class CreatorNamedLine(val city: String) {
                    val zip: String = ""
                    @JsonCreator constructor(@JsonProperty("town") city: CharSequence) : this(city.toString())
                }
                class CreatorNamedFactory(val city: String) {
                    val zip: String = ""
                    companion object {
                        @JvmStatic @JsonCreator
                        fun of(@JsonProperty("town") city: String): CreatorNamedFactory = CreatorNamedFactory(city)
                    }
                }
                // An instance function is no creator: a data class's copy carries the primary parameter's name.
                data class CreatorNamedData(@JsonProperty("town") val city: String) {
                    fun moved(@JsonProperty("zone") city: String): CreatorNamedData = copy(city = city)
                }
                class CreatorNamedState(val id: String) {
                    var line: CreatorNamedLine = CreatorNamedLine("l")
                    var factory: CreatorNamedFactory = CreatorNamedFactory("f")
                    var data: CreatorNamedData = CreatorNamedData("d")
                    ON_SOURCING
                }
                """,
                listOf(
                    "state.id",
                    "state.line",
                    "state.line.zip",
                    "state.factory",
                    "state.factory.zip",
                    "state.data",
                    "state.data.town",
                ),
                "a name on a parameter of a creator other than the primary constructor renames the property the " +
                    "parameter's name links to, as the compiler does not read: that property has no constant; an " +
                    "instance function is no creator",
                absent = listOf("state.line.city", "state.factory.city"),
            ),
            Row(
                "JavaSetterState",
                "",
                listOf("state.id", "state.shown"),
                "a Java bean's setter is a site: a name on it, or @JsonIgnore, leaves its property no constant",
                absent = listOf("state.city", "state.zip", "state.secret"),
                java = """
                package sample;

                import com.fasterxml.jackson.annotation.JsonIgnore;
                import com.fasterxml.jackson.annotation.JsonProperty;
                import com.fasterxml.jackson.annotation.JsonSetter;

                public class JavaSetterState {
                    public String id = "";
                    private String city = "";
                    private String zip = "";
                    private final String secret = "";
                    private String shown = "";

                    public String getCity() { return city; }
                    @JsonProperty("town")
                    public void setCity(String city) { this.city = city; }
                    public String getZip() { return zip; }
                    @JsonSetter("zone")
                    public void setZip(String zip) { this.zip = zip; }
                    public String getSecret() { return secret; }
                    @JsonIgnore
                    public void setSecret(String secret) { }
                    public String getShown() { return shown; }
                    public void setShown(String shown) { this.shown = shown; }

                    public void onSourcing(JavaSetterStateDone event) { }
                }
                """,
            ),
            Row(
                "JavaReadOnlyState",
                """
                @Target(AnnotationTarget.FUNCTION)
                @Retention(AnnotationRetention.RUNTIME)
                @JacksonAnnotationsInside
                @JsonFormat(shape = JsonFormat.Shape.STRING)
                annotation class ReadOnlyShape
                """,
                listOf(
                    "state.id",
                    "state.kept",
                    "state.held",
                    "state.label",
                    "state.shaped",
                    "state.marked",
                    "state.bundled",
                ),
                "an ignored setter beside an accessor named explicitly (the read-only idiom), or marked so Jackson " +
                    "infers its name (@JsonFormat), drops the setter alone: Jackson goes on writing the property, " +
                    "which keeps its constant",
                java = """
                package sample;

                import com.fasterxml.jackson.annotation.JsonFormat;
                import com.fasterxml.jackson.annotation.JsonIgnore;
                import com.fasterxml.jackson.annotation.JsonProperty;

                public class JavaReadOnlyState {
                    public String id = "";
                    private final String kept = "";
                    @JsonProperty
                    private String held = "";
                    private final String shaped = "";
                    @JsonFormat(shape = JsonFormat.Shape.STRING)
                    private String marked = "";

                    @JsonProperty
                    public String getKept() { return kept; }
                    @JsonIgnore
                    public void setKept(String kept) { }
                    public String getHeld() { return held; }
                    @JsonIgnore
                    public void setHeld(String held) { this.held = held; }
                    @JsonProperty
                    public String getLabel() { return "l"; }
                    @JsonIgnore
                    public void setLabel(String label) { }
                    @JsonFormat(shape = JsonFormat.Shape.STRING)
                    public String getShaped() { return shaped; }
                    @JsonIgnore
                    public void setShaped(String shaped) { }
                    public String getMarked() { return marked; }
                    @JsonIgnore
                    public void setMarked(String marked) { this.marked = marked; }
                    @ReadOnlyShape
                    public String getBundled() { return "b"; }
                    @JsonIgnore
                    public void setBundled(String bundled) { }

                    public void onSourcing(JavaReadOnlyStateDone event) { }
                }
                """,
            ),
            Row(
                "InheritedNameState",
                """
                open class InheritedNameBase(@JsonProperty("town") val city: String)
                class InheritedNameLine(city: String) : InheritedNameBase(city)
                open class InheritedNamePlain(val city: String)
                class InheritedNameRenamed(@JsonProperty("zone") city: String) : InheritedNamePlain(city)
                class InheritedNameState(val id: String) {
                    var base: InheritedNameBase = InheritedNameBase("b")
                    var line: InheritedNameLine = InheritedNameLine("l")
                    var renamed: InheritedNameRenamed = InheritedNameRenamed("r")
                    ON_SOURCING
                }
                """,
                // Jackson writes renamed's property as zone, where the state's schema describes it as city; line's
                // follows the base's parameter, as Kotlin 2.4 compiles a name with no use-site target onto the field.
                listOf("state.id", "state.base", "state.base.town", "state.line", "state.line.town", "state.renamed"),
                "a name on a constructor parameter names the property where its class is written; for a property " +
                    "the written class inherits, the superclass's names it through the field, the subclass's own " +
                    "parameter leaves it no constant",
                absent = listOf("state.line.city"),
            ),
            Row(
                "JavaInterfaceFormatState",
                "class JavaInterfaceFormatPoint(val x: Int, val y: Int)",
                listOf("state.id", "state.point"),
                "a Java interface's getter is read with the getter that overrides it: its @JsonFormat ends the path",
                refusal = ARRAY_FORMAT,
                java = """
                package sample;

                import com.fasterxml.jackson.annotation.JsonFormat;

                interface JavaInterfaceFormatView {
                    @JsonFormat(shape = JsonFormat.Shape.ARRAY)
                    JavaInterfaceFormatPoint getPoint();
                }

                public class JavaInterfaceFormatState implements JavaInterfaceFormatView {
                    public String id = "";
                    private JavaInterfaceFormatPoint point = new JavaInterfaceFormatPoint(0, 0);

                    @Override
                    public JavaInterfaceFormatPoint getPoint() { return point; }

                    public void onSourcing(JavaInterfaceFormatStateDone event) { }
                }
                """,
            ),
            // Where the independent read of c3e63b5d19 found Jackson reading a mark the compiler did not.
            Row(
                "SetterWriteOnlyState",
                """
                class SetterWriteOnlyState(val id: String) {
                    val pin: String get() = "p"
                    val shown: String = ""
                    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
                    fun setPin(value: String) = Unit
                    ON_SOURCING
                }
                """,
                listOf("state.id", "state.shown"),
                "WRITE_ONLY on a bean setter function leaves the property no constant, a getter saying nothing",
                refusal = "state (sample.SetterWriteOnlyState): pin, ",
            ),
            Row(
                "JavaSetterWriteOnlyState",
                "",
                listOf("state.id", "state.shown"),
                "WRITE_ONLY on a Java bean's setter leaves the property no constant, beside a computed getter or a " +
                    "public field",
                java = """
                package sample;

                import com.fasterxml.jackson.annotation.JsonProperty;

                public class JavaSetterWriteOnlyState {
                    public String id = "";
                    public String code = "";
                    private String shown = "";

                    public String getPin() { return "p"; }
                    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
                    public void setPin(String pin) { }
                    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
                    public void setCode(String code) { this.code = code; }
                    public String getShown() { return shown; }

                    public void onSourcing(JavaSetterWriteOnlyStateDone event) { }
                }
                """,
                refusal = "state (sample.JavaSetterWriteOnlyState): pin, ",
            ),
            Row(
                "CreatorWriteOnlyState",
                """
                class CreatorWriteOnlyLine(val city: String) {
                    val zip: String = ""
                    @JsonCreator
                    constructor(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) city: String = "", n: Int = 0) : this(city)
                }
                class CreatorWriteOnlyState(val id: String) {
                    var line: CreatorWriteOnlyLine = CreatorWriteOnlyLine("l")
                    ON_SOURCING
                }
                """,
                listOf("state.id", "state.line", "state.line.zip"),
                "WRITE_ONLY on another constructor's parameter leaves the property no constant",
                refusal = "state (sample.CreatorWriteOnlyState): line.city, ",
            ),
            Row(
                "HiddenNameState",
                """
                open class HiddenParamBase(@param:JsonProperty("town") val city: String)
                class HiddenParamLine(city: String) : HiddenParamBase(city)
                open class HiddenFieldBase(@JsonProperty("town") open val city: String)
                class HiddenFieldLine(override val city: String) : HiddenFieldBase(city)
                class HiddenCreatorLine(@param:JsonProperty("town") val city: String, val zip: String) {
                    // Written, as the creator reads it, so that a snapshot reads back what the line holds.
                    var n: Int = 0
                    @JsonCreator constructor(zip: String, n: Int) : this("c", zip) { this.n = n }
                }
                class HiddenNameState(val id: String) {
                    var param: HiddenParamLine = HiddenParamLine("p")
                    var field: HiddenFieldLine = HiddenFieldLine("f")
                    var creator: HiddenCreatorLine = HiddenCreatorLine("c", "z")
                    ON_SOURCING
                }
                """,
                listOf(
                    "state.id",
                    "state.param",
                    "state.field",
                    "state.field.city",
                    "state.creator",
                    "state.creator.zip",
                    "state.creator.n",
                ),
                "a @param: name on a superclass's parameter, a name on one whose field a subclass declares anew, or " +
                    "a @param: name on the primary constructor's beside another @JsonCreator, is one Jackson may not " +
                    "read: never the constant",
                absent = listOf("state.field.town"),
            ),
            Row(
                "HideParamState",
                """
                @Target(AnnotationTarget.VALUE_PARAMETER, AnnotationTarget.ANNOTATION_CLASS)
                @Retention(AnnotationRetention.RUNTIME)
                @JacksonAnnotationsInside
                @JsonIgnore
                annotation class HideParam
                open class HideParamBase(val city: String, val zip: String)
                class HideParamLine(@HideParam city: String, zip: String) : HideParamBase(city, zip)
                class HideParamState(val id: String) {
                    var line: HideParamLine = HideParamLine("c", "z")
                    ON_SOURCING
                }
                """,
                listOf("state.id", "state.line", "state.line.zip"),
                "@JsonIgnore bundled on a creator's parameter drops the property",
            ),
            Row(
                "InheritedWriteOnlyState",
                """
                open class InheritedWriteOnlyBase(
                    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String,
                    val shown: String,
                )
                class InheritedWriteOnlySub(pin: String = "", shown: String) : InheritedWriteOnlyBase(pin, shown)
                class InheritedWriteOnlyState(val id: String) {
                    var sub: InheritedWriteOnlySub = InheritedWriteOnlySub("p", "s")
                    ON_SOURCING
                }
                """,
                listOf("state.id", "state.sub", "state.sub.shown"),
                "WRITE_ONLY on a superclass's constructor parameter leaves the property no constant where a subclass " +
                    "is written",
                refusal = "state (sample.InheritedWriteOnlyState): sub.pin, ",
            ),
            Row(
                "LeafKeyState",
                """
                class LeafKeyItem(val code: String)
                class LeafKeyState(val id: String) {
                    var isPrimary: LeafKeyItem = LeafKeyItem("p")
                    var URL: LeafKeyItem = LeafKeyItem("u")
                    ON_SOURCING
                }
                """,
                listOf("state.id", "state.isPrimary", "state.URL"),
                "a property query leaf is keyed by the property's declared name, isPrimary and URL as Kotlin names them",
            ),
        )
    }
}
