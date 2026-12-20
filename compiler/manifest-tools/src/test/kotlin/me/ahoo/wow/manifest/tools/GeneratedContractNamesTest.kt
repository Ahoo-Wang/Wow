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
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.ErrorManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.codegen.ContractSources
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.shadowing.AggregateTypeState
import me.ahoo.wow.manifest.tools.shadowing.CatalogState
import me.ahoo.wow.manifest.tools.shadowing.EntryState
import me.ahoo.wow.manifest.tools.shadowing.OwnershipState
import me.ahoo.wow.manifest.tools.shadowing.QueryFieldState
import me.ahoo.wow.manifest.tools.shadowing.State
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test

/**
 * The contract and its state views name Kotlin's types by their qualified names (#5527, #5666), so the generated
 * sources compile whatever the domain names its classes and aggregates: a copied `List` or `String`, an aggregate
 * `string`, whose object in the contract is `String`.
 */
@OptIn(ExperimentalCompilerApi::class)
class GeneratedContractNamesTest {
    /** The contract of the [aggregates], each by its name to its state, completed as the plugin does. */
    private fun contract(vararg aggregates: Pair<String, Class<*>>): Manifest {
        val fragment = Manifest(
            contexts = listOf(
                ContextManifest(
                    "audit",
                    aggregates = aggregates.map { (aggregate, state) ->
                        AggregateManifest(
                            aggregate,
                            state = StateManifest(Manifest.schemaRef(state.name)),
                            commands = listOf(
                                CommandManifest("Create", schema = Manifest.schemaRef("audit.api.Create"))
                            ),
                        )
                    },
                ),
            ),
        ).copyWith(defs = mapOf("audit.api.Create" to mapOf("type" to "object")))
        return SchemaIntrospector(javaClass.classLoader).complete(fragment)
    }

    /** The contract's sources, its query fields included, with no domain class on the api's class path. */
    private fun sources(vararg aggregates: Pair<String, Class<*>>): List<ContractSources.Source> =
        ContractSources.of(contract(*aggregates), mapOf("audit" to "audit.api"), queryFields = true) { false }

    /** Compiles [sources] against the test's class path, as an api module compiles its generated contract. */
    private fun compile(sources: List<ContractSources.Source>) {
        val result = KotlinCompilation().apply {
            inheritClassPath = true
            this.sources = sources.map { SourceFile.kotlin(it.path.substringAfterLast('/'), it.text) }
            jvmTarget = "21"
        }.compile()
        result.exitCode.assert().withFailMessage { result.messages + "\n" + sources.joinToString("\n") { it.text } }
            .isEqualTo(KotlinCompilation.ExitCode.OK)
    }

    @Test
    fun `classes and aggregates named as Kotlin's types should leave those types spelled by their qualified names`() {
        val sources = sources("string" to CatalogState::class.java)
        sources.single { it.path.endsWith("CatalogStateView.kt") }.text.assert()
            .contains("val grouping: CatalogStateView.List? = null,")
            .contains("val tag: CatalogStateView.String? = null,")
            .contains("val values: kotlin.collections.List<kotlin.String> = kotlin.collections.emptyList(),")
            .contains("val codes: kotlin.collections.Set<kotlin.Int> = kotlin.collections.emptySet(),")
            .contains("val counts: kotlin.collections.Map<kotlin.String, kotlin.Long> = kotlin.collections.emptyMap(),")
            .contains("public data class List(\n        val title: kotlin.String,")
        sources.single { it.path.endsWith("AuditContract.kt") }.text.assert()
            .contains("public object String : me.ahoo.wow.api.query.SnapshotProperties()")
            .contains("public const val NAME: kotlin.String = \"string\"")
        compile(sources)
    }

    @Test
    fun `a view should spell Kotlin's types by their qualified names whatever it copies`() {
        val sources = sources("catalog" to EntryState::class.java)
        sources.single { it.path.endsWith("EntryStateView.kt") }.text.assert()
            .contains("val grouping: EntryStateView.Entry? = null,")
            .contains("val values: kotlin.collections.List<kotlin.String> = kotlin.collections.emptyList(),")
        compile(sources)
    }

    @Test
    fun `aggregates and states named as Wow's types should leave those types spelled by their qualified names`() {
        val sources = sources(
            "ownership" to OwnershipState::class.java,
            "aggregate-type" to AggregateTypeState::class.java,
            "query-field" to QueryFieldState::class.java,
            "state" to State::class.java,
        )
        sources.forEach { it.text.assert().doesNotContain("\nimport ") }
        sources.single { it.path.endsWith("AuditContract.kt") }.text.assert()
            .contains("public object Ownership : me.ahoo.wow.api.query.SnapshotProperties()")
            .contains(
                "public val OWNERSHIP: me.ahoo.wow.api.aggregate.Ownership = me.ahoo.wow.api.aggregate.Ownership."
            )
            .contains("public object AggregateType : me.ahoo.wow.api.query.SnapshotProperties()")
            .contains(
                "public val TYPE: me.ahoo.wow.api.aggregate.AggregateType = me.ahoo.wow.api.aggregate.AggregateType("
            )
            .contains("public object QueryField : me.ahoo.wow.api.query.SnapshotProperties()")
            .contains(
                "me.ahoo.wow.api.query.QueryField<kotlin.String> = me.ahoo.wow.api.query.QueryField.of(\"state.path\")"
            )
        sources.single { it.path.endsWith("/StateView.kt") }.text.assert()
            .contains(
                "@me.ahoo.wow.api.read.StateView(\"audit.state\")\n@me.ahoo.wow.api.annotation.WowGenerated\n" +
                    "public data class StateView(",
            )
        compile(sources)
    }

    @Test
    fun `an aggregate named errors should keep its object apart from the context's shared codes`() {
        // The codes the context shares are an `object Errors` of `AuditContract`, so the aggregate `errors` is
        // `ErrorsAggregate`, with or without them, as the TypeScript contract names its member (#6945).
        listOf(listOf(ErrorManifest("audit.closed", 409)), emptyList()).forEach { shared ->
            val fragment = Manifest(
                contexts = listOf(
                    ContextManifest(
                        "audit",
                        aggregates = listOf(
                            AggregateManifest(
                                "errors",
                                state = StateManifest(Manifest.schemaRef(CatalogState::class.java.name)),
                                commands = listOf(
                                    CommandManifest("Create", schema = Manifest.schemaRef("audit.api.Create"))
                                ),
                            ),
                        ),
                        errors = shared,
                    ),
                ),
            ).copyWith(defs = mapOf("audit.api.Create" to mapOf("type" to "object")))
            val contract = SchemaIntrospector(javaClass.classLoader).complete(fragment)
            val sources = ContractSources.of(contract, mapOf("audit" to "audit.api"), queryFields = true) { false }
            val text = sources.single { it.path.endsWith("AuditContract.kt") }.text
            text.assert().contains("public object ErrorsAggregate : me.ahoo.wow.api.query.SnapshotProperties()")
            text.contains("\n    public object Errors {").assert().isEqualTo(shared.isNotEmpty())
            compile(sources)
        }
    }

    @Test
    fun `an aggregate named wait should keep its object apart from the context's wait hops`() {
        // The context's contract always declares `object Wait`, its hops: the aggregate `wait` is `WaitAggregate`.
        val sources = sources("wait" to CatalogState::class.java)
        sources.single { it.path.endsWith("AuditContract.kt") }.text.assert()
            .contains("public object WaitAggregate : me.ahoo.wow.api.query.SnapshotProperties()")
            .contains("\n    public object Wait {")
        compile(sources)
    }
}
