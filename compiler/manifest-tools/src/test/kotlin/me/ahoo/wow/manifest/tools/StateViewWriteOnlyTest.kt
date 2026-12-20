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
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.codegen.ContractSources
import me.ahoo.wow.manifest.tools.codegen.StateFields
import me.ahoo.wow.manifest.tools.codegen.StateViewSources
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.WowJson
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import java.net.URLClassLoader

/**
 * The contract's view of a state with a write-only property ([StateViewSources]), and its query fields: no read
 * answers such a property and no published stream carries it (`guide/manifest`), so a view cannot require it, and no
 * query takes its path. A state's class holds no property Wow's JSON does not write (#9143): a property is write-only
 * in a state's schema where a declared schema marks it so ([DECLARED]), the class writing it, or in a schema written by
 * hand ([probe]).
 */
@OptIn(ExperimentalCompilerApi::class)
class StateViewWriteOnlyTest {
    /** A state whose secret no read answers: a write-only property its declared schema marks. */
    data class VaultState(val id: String, val secret: String = "")

    /** A state whose every property is write-only. */
    data class PinState(val pin: String = "")

    /** A class of the domain a view copies, whose every property is write-only. */
    data class SealedCard(val cvv: String = "")

    /** A state that holds a [SealedCard]. */
    data class CardState(val id: String, val card: SealedCard)

    /** A tag whose one property is write-only and optional: a view on main read it, a data class of a null field. */
    data class Tag(val code: String? = null)

    /** A state that holds a [Tag]. */
    data class TaggedState(val id: String, val tag: Tag)

    /** An entry whose `secret` is an ordinary property. */
    data class LedgerEntry(val secret: String)

    /** A state whose own `secret` is write-only, beside an entry whose `secret` is not. */
    data class LedgerState(val id: String, val secret: String = "", val entry: LedgerEntry)

    /**
     * The context `shop` of the aggregate `probe`, whose state `shop.ProbeState` has the [properties] a test writes
     * by hand, each required, beside [defs].
     */
    private fun probe(properties: Map<String, Any?>, defs: Map<String, Any?> = emptyMap()): Manifest = probeOf(
        mapOf(
            "type" to "object",
            "properties" to mapOf("id" to mapOf("type" to "string")) + properties,
            "required" to listOf("id") + properties.keys,
            "x-wow-class" to "shop.ProbeState",
        ),
        defs,
    )

    /** The context `shop` of the aggregate `probe`, whose state `shop.ProbeState` is [state], beside [defs]. */
    private fun probeOf(state: Map<String, Any?>, defs: Map<String, Any?> = emptyMap()): Manifest {
        val aggregate = AggregateManifest("probe", state = StateManifest(Manifest.schemaRef("shop.ProbeState")))
        val context = ContextManifest("shop", aggregates = listOf(aggregate))
        return Manifest(contexts = listOf(context), defs = defs + ("shop.ProbeState" to state))
    }

    /**
     * The context `shop` of the aggregate [name] of [state], its schema introspected as the plugin does, with the
     * declared schemas of [DECLARED].
     */
    private fun contract(state: Class<*>, name: String): Manifest {
        val context = ContextManifest(
            "shop",
            aggregates = listOf(AggregateManifest(name = name, state = StateManifest(Manifest.schemaRef(state.name)))),
        )
        return SchemaIntrospector(javaClass.classLoader, DECLARED).complete(Manifest(contexts = listOf(context)))
    }

    /** The context's views, no class of the domain on the api's class path: a view copies what it holds. */
    private fun views(contract: Manifest): List<ContractSources.Source> =
        StateViewSources(contract.defs, mapOf("shop" to "shop.contract")) { false }.of(contract.contexts.single())

    /** The query paths of the one aggregate's state of [contract], as its `<Context>Contract` names them. */
    private fun queryPaths(contract: Manifest): List<String> =
        StateFields.of(contract.contexts.single().aggregates.single().state.schema, contract.defs).map { it.path }

    /** Compiles [source] as an api module compiles its generated contract, and loads the class [name] of it. */
    private fun compiled(source: ContractSources.Source, name: String): Class<*> {
        val result = KotlinCompilation().apply {
            inheritClassPath = true
            this.sources = listOf(SourceFile.kotlin(source.path.substringAfterLast('/'), source.text))
            jvmTarget = "21"
        }.compile()
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val loader = URLClassLoader(arrayOf(result.outputDirectory.toURI().toURL()), javaClass.classLoader)
        return Class.forName(name, true, loader)
    }

    /** The view [source] generates, compiled, reading [state] as Wow's JSON stores it. */
    private fun read(source: ContractSources.Source, name: String, state: Any): Any =
        read(compiled(source, name), state)

    /** The compiled [view] reading [state] as Wow's JSON stores it. */
    private fun read(view: Class<*>, state: Any): Any =
        WowJson.mapper.treeToValue(WowJson.mapper.valueToTree<JsonNode>(state), view)

    @Test
    fun `a view should not require a write-only property, which no read answers`() {
        views(contract(VaultState::class.java, "vault")).single().text.assert()
            .contains("val id: kotlin.String,")
            .doesNotContain("secret")
    }

    @Test
    fun `the generated view should read the state as Wow's JSON stores it, without its secret`() {
        val source = views(contract(VaultState::class.java, "vault")).single()
        read(source, "shop.contract.VaultStateView", VaultState("v-1", "s3cr3t")).toString().assert()
            .isEqualTo("VaultStateView(id=v-1)")
    }

    @Test
    fun `the generated view should read a state whose every property is write-only`() {
        val type = compiled(views(contract(PinState::class.java, "pin")).single(), "shop.contract.PinStateView")
        val view = read(type, PinState("1234"))
        view.toString().assert().isEqualTo("PinStateView()")
        view.assert().isEqualTo(read(type, PinState("5678")))
        view.hashCode().assert().isEqualTo(read(type, PinState("5678")).hashCode())
    }

    @Test
    fun `a copied class of no field left should compare and print as the data class main read it as`() {
        val source = views(contract(TaggedState::class.java, "tagged")).single()
        val type = compiled(source, "shop.contract.TaggedStateView")
        val view = read(type, TaggedState("t-1", Tag("a")))
        view.toString().assert().isEqualTo("TaggedStateView(id=t-1, tag=Tag())")
        view.assert().isEqualTo(read(type, TaggedState("t-1", Tag("b"))))
        view.hashCode().assert().isEqualTo(read(type, TaggedState("t-1", Tag("b"))).hashCode())
        view.assert().isNotEqualTo(read(type, TaggedState("t-2", Tag("a"))))
    }

    @Test
    fun `the generated view should read a state through a copied class whose every property is write-only`() {
        val source = views(contract(CardState::class.java, "card")).single()
        read(source, "shop.contract.CardStateView", CardState("c-1", SealedCard("123"))).toString().assert()
            .isEqualTo("CardStateView(card=SealedCard(), id=c-1)")
    }

    @Test
    fun `the contract should name no query field of a write-only property, which no query takes`() {
        queryPaths(contract(VaultState::class.java, "vault")).assert().containsExactly("state.id")
    }

    @Test
    fun `the contract should name no query field below a copied class of a write-only property`() {
        queryPaths(contract(CardState::class.java, "card")).assert().containsExactlyInAnyOrder("state.id", "state.card")
    }

    @Test
    fun `a property whose definition is write-only should be no field of the view nor a query field`() {
        val manifest = probe(
            mapOf("token" to mapOf("\$ref" to Manifest.schemaRef("shop.Token"))),
            mapOf("shop.Token" to mapOf("type" to "string", "writeOnly" to true)),
        )
        views(manifest).single().text.assert().contains("val id: kotlin.String,").doesNotContain("token")
        queryPaths(manifest).assert().containsExactly("state.id")
    }

    @Test
    fun `a property an allOf member marks write-only should be no field of the view nor a query field`() {
        val manifest = probe(
            mapOf("pin" to mapOf("allOf" to listOf(mapOf("type" to "string"), mapOf("writeOnly" to true)))),
        )
        views(manifest).single().text.assert().contains("val id: kotlin.String,").doesNotContain("pin")
        queryPaths(manifest).assert().containsExactly("state.id")
    }

    @Test
    fun `the mark should be read where a property is, a definition it refers to kept elsewhere`() {
        val token = Manifest.schemaRef("shop.Token")
        val manifest = probe(
            mapOf(
                "secret" to mapOf("\$ref" to token, "writeOnly" to true),
                "shown" to mapOf("\$ref" to token),
            ),
            mapOf("shop.Token" to mapOf("type" to "string")),
        )
        views(manifest).single().text.assert()
            .contains("val shown: kotlin.String,")
            .doesNotContain("secret")
        queryPaths(manifest).assert().containsExactlyInAnyOrder("state.id", "state.shown")
    }

    @Test
    fun `a write-only property of a schema no view types should not fail the generation`() {
        val manifest = probe(mapOf("counter" to mapOf("type" to "integer", "writeOnly" to true)))
        views(manifest).single().text.assert().contains("val id: kotlin.String,").doesNotContain("counter")
    }

    @Test
    fun `a state of write-only properties alone should keep its view, a plain class`() {
        val manifest = contract(PinState::class.java, "pin")
        StateViewSources(manifest.defs, mapOf("shop" to "shop.contract")) { false }
            .namesOf(manifest.contexts.single()).assert().containsExactly("shop.contract.PinStateView")
        views(manifest).single().text.assert()
            .contains("public class PinStateView()")
            .doesNotContain("data class")
    }

    @Test
    fun `a same-named ordinary property elsewhere should stay a field and a query field`() {
        val manifest = contract(LedgerState::class.java, "ledger")
        val source = views(manifest).single()
        source.text.assert().contains("public data class LedgerEntry(\n        val secret: kotlin.String,\n    )")
        queryPaths(manifest).assert().containsExactlyInAnyOrder("state.id", "state.entry", "state.entry.secret")
        read(source, "shop.contract.LedgerStateView", LedgerState("l-1", "s3cr3t", LedgerEntry("shown"))).toString()
            .assert().isEqualTo("LedgerStateView(entry=LedgerEntry(secret=shown), id=l-1)")
    }

    @Test
    fun `a name one allOf part marks write-only should be left out whichever part comes last`() {
        val marked = mapOf("properties" to mapOf("secret" to mapOf("type" to "string", "writeOnly" to true)))
        val plain = mapOf("properties" to mapOf("secret" to mapOf("type" to "string")), "required" to listOf("secret"))
        listOf(listOf(marked, plain), listOf(plain, marked)).forEach { parts ->
            val manifest = probeOf(
                mapOf(
                    "type" to "object",
                    "properties" to mapOf("id" to mapOf("type" to "string")),
                    "required" to listOf("id"),
                    "allOf" to parts,
                    "x-wow-class" to "shop.ProbeState",
                ),
            )
            views(manifest).single().text.assert().contains("val id: kotlin.String,").doesNotContain("secret")
            queryPaths(manifest).assert().containsExactly("state.id")
        }
    }

    @Test
    fun `a state whose properties all sit in allOf parts should get a view and query fields (#9010)`() {
        val mixed = probeOf(
            mapOf(
                "type" to "object",
                "allOf" to listOf(
                    mapOf(
                        "properties" to mapOf(
                            "id" to mapOf("type" to "string"),
                            "secret" to mapOf("type" to "string", "writeOnly" to true),
                        ),
                        "required" to listOf("id", "secret"),
                    ),
                ),
                "x-wow-class" to "shop.ProbeState",
            ),
        )
        views(mixed).single().text.assert()
            .contains("val id: kotlin.String,")
            .doesNotContain("secret")
        queryPaths(mixed).assert().containsExactly("state.id")

        val writeOnlyOnly = probeOf(
            mapOf(
                "type" to "object",
                "allOf" to listOf(
                    mapOf("properties" to mapOf("pin" to mapOf("type" to "string", "writeOnly" to true))),
                ),
                "x-wow-class" to "shop.ProbeState",
            ),
        )
        views(writeOnlyOnly).single().text.assert()
            .contains("public class ProbeStateView()")
            .doesNotContain("data class")
        queryPaths(writeOnlyOnly).assert().isEmpty()
    }

    @Test
    fun `a state with ref allOf parts and ref beside properties should read base fields and write-only marks (#9011)`() {
        val base = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "id" to mapOf("type" to "string"),
                "x" to mapOf("type" to "string", "writeOnly" to true),
            ),
            "required" to listOf("id"),
        )
        val extra = mapOf(
            "properties" to mapOf("x" to mapOf("type" to "string"), "note" to mapOf("type" to "string")),
            "required" to listOf("x", "note"),
        )
        val refPart = mapOf("\$ref" to Manifest.schemaRef("shop.Base"))
        listOf(
            listOf(refPart, extra) to "ProbeStateView(id=p-1, note=ok)",
            listOf(extra, refPart) to "ProbeStateView(note=ok, id=p-1)",
        ).forEach { (parts, expectedToString) ->
            val manifest = probeOf(
                mapOf(
                    "type" to "object",
                    "allOf" to parts,
                    "x-wow-class" to "shop.ProbeState",
                ),
                defs = mapOf("shop.Base" to base),
            )
            val source = views(manifest).single()
            source.text.assert()
                .contains("val id: kotlin.String,")
                .contains("val note: kotlin.String,")
                .doesNotContain("val x:")
            val viewClass = compiled(source, "shop.contract.ProbeStateView")
            val decoded = WowJson.mapper.readValue("""{"id":"p-1","note":"ok"}""", viewClass)
            decoded.toString().assert().isEqualTo(expectedToString)
            queryPaths(manifest).assert().containsExactlyInAnyOrder("state.id", "state.note")
        }

        val besideProps = probeOf(
            mapOf(
                "\$ref" to Manifest.schemaRef("shop.Base"),
                "properties" to mapOf("extra" to mapOf("type" to "string")),
                "required" to listOf("extra"),
                "x-wow-class" to "shop.ProbeState",
            ),
            defs = mapOf("shop.Base" to base),
        )
        views(besideProps).single().text.assert()
            .contains("val id: kotlin.String,")
            .contains("val extra: kotlin.String,")
            .doesNotContain("val x:")
        queryPaths(besideProps).assert().containsExactlyInAnyOrder("state.id", "state.extra")
        StateFields.writeOnlyNames(besideProps.defs["shop.ProbeState"] as Map<*, *>, besideProps.defs)
            .assert().containsExactly("x")
    }

    @Test
    fun `ref beside allOf and required, nested copied ref class, and cyclic ref parts terminate cleanly (#9011)`() {
        val base = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "name" to mapOf("type" to "string"),
                "parent" to mapOf("\$ref" to Manifest.schemaRef("shop.Base")),
            ),
        )
        val nestedCopy = mapOf(
            "\$ref" to Manifest.schemaRef("shop.Base"),
            "properties" to mapOf("tag" to mapOf("type" to "string")),
            "required" to listOf("tag"),
            "x-wow-class" to "shop.NestedCopy",
        )
        val manifest = probeOf(
            mapOf(
                "type" to "object",
                "allOf" to listOf(
                    mapOf("\$ref" to Manifest.schemaRef("shop.Base")),
                    mapOf("\$ref" to Manifest.schemaRef("shop.Cycle")),
                    mapOf(
                        "properties" to mapOf(
                            "nested" to mapOf("\$ref" to Manifest.schemaRef("shop.NestedCopy")),
                            "req" to mapOf("\$ref" to Manifest.schemaRef("shop.Base"), "required" to listOf("name")),
                            "composed" to mapOf(
                                "\$ref" to Manifest.schemaRef("shop.Base"),
                                "allOf" to listOf(mapOf("properties" to mapOf("code" to mapOf("type" to "string")))),
                            ),
                        ),
                        "required" to listOf("nested"),
                    ),
                ),
                "x-wow-class" to "shop.ProbeState",
            ),
            defs = mapOf(
                "shop.Base" to base,
                "shop.NestedCopy" to nestedCopy,
                "shop.Cycle" to mapOf("allOf" to listOf(mapOf("\$ref" to Manifest.schemaRef("shop.ProbeState")))),
            ),
        )
        val context = manifest.contexts.single()
        val aggregate = context.aggregates.single()
        val viewSources = StateViewSources(manifest.defs, mapOf("shop" to "shop.contract")) { false }
        val byPath = StateFields.of(aggregate.state.schema, manifest.defs) { schema, field ->
            viewSources.typeOf(context, aggregate, schema, field)
        }.associate { it.path to it.type }
        byPath.keys.assert().containsExactlyInAnyOrder(
            "state.name", "state.parent",
            "state.nested", "state.nested.name", "state.nested.parent", "state.nested.tag",
            "state.req", "state.req.name", "state.req.parent",
            "state.composed", "state.composed.name", "state.composed.parent", "state.composed.code",
        )
        byPath["state.req.name"].assert().isEqualTo("kotlin.String")
        byPath["state.name"].assert().isEqualTo("kotlin.String?")
    }

    private companion object {
        /** An object schema of [properties], [required] of them, each a string or as given. */
        fun declared(required: List<String>, vararg properties: Pair<String, String>): String =
            properties.joinToString(",", """{"type":"object","properties":{""", "},") { (name, schema) ->
                "\"$name\":$schema"
            } + """"required":[${required.joinToString(",") { "\"$it\"" }}]}"""

        const val STRING = """{"type":"string"}"""
        const val WRITE_ONLY_STRING = """{"type":"string","writeOnly":true}"""

        /**
         * The declared schemas of classes whose property is write-only, which the class writes (`wow { schemaOverrides }`,
         * a class's schema the author declares whole).
         */
        val DECLARED: Map<String, String> = mapOf(
            VaultState::class.java.name to declared(listOf("id"), "id" to STRING, "secret" to WRITE_ONLY_STRING),
            PinState::class.java.name to declared(emptyList(), "pin" to WRITE_ONLY_STRING),
            SealedCard::class.java.name to declared(emptyList(), "cvv" to WRITE_ONLY_STRING),
            Tag::class.java.name to declared(emptyList(), "code" to """{"type":["string","null"],"writeOnly":true}"""),
            // In the order the build sorts a class's properties.
            LedgerState::class.java.name to declared(
                listOf("entry", "id"),
                "entry" to """{"type":"object","properties":{"secret":$STRING},"required":["secret"],""" +
                    """"x-wow-class":"${LedgerEntry::class.java.name}"}""",
                "id" to STRING,
                "secret" to WRITE_ONLY_STRING,
            ),
        )
    }
}
