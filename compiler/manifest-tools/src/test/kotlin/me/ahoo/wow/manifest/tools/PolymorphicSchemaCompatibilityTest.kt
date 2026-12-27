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

@file:OptIn(me.ahoo.wow.api.annotation.InternalWowApi::class)

package me.ahoo.wow.manifest.tools

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.QueryManifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.compat.snapshotsStay
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * The generated schemas of polymorphic classes (`@JsonTypeInfo`): each union an `anyOf` of `$ref`s with
 * `x-wow-type-id`, and each subtype a flat object carrying its discriminator directly, whose members and referenced
 * definitions are compared like any other schema.
 */
class PolymorphicSchemaCompatibilityTest {
    data class Payload(val secret: String)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(Choice.First::class, name = "first"),
        JsonSubTypes.Type(Choice.Second::class, name = "second"),
    )
    sealed interface Choice {
        data class First(val payload: Payload) : Choice

        data class Second(val inner: Inner) : Choice
    }

    /** A polymorphic class inside a subtype of another. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    @JsonSubTypes(
        JsonSubTypes.Type(Inner.Leaf::class, name = "leaf"),
        JsonSubTypes.Type(Inner.Node::class, name = "node")
    )
    sealed interface Inner {
        data class Leaf(val payload: Payload) : Inner

        /** A recursive subtype: a node of nodes. */
        data class Node(val children: List<Inner>) : Inner
    }

    class State {
        var choice: Choice = Choice.First(Payload("secret"))
    }

    @TempDir
    lateinit var directory: File

    private val manifest = SchemaIntrospector(javaClass.classLoader).complete(
        Manifest(
            service = ServiceInfo("polymorphic-service", "10.0.1"),
            contexts = listOf(
                ContextManifest(
                    "poly",
                    aggregates = listOf(
                        AggregateManifest(
                            "choice",
                            state = StateManifest(Manifest.schemaRef(State::class.java.name)),
                            queries = listOf(QueryManifest("snapshot")),
                        ),
                    ),
                ),
            ),
        ),
    )

    /** The manifest with [Payload]'s required `secret` gone, the references to it unchanged. */
    private fun withoutSecret(): Manifest {
        val key = SchemaIntrospectorFixtures.keyOf(manifest, Payload::class.java)

        @Suppress("UNCHECKED_CAST")
        val payload = manifest.defs.getValue(key) as Map<String, Any?>
        (payload["properties"] as Map<*, *>).keys.assert().containsExactly("secret")
        val changed = payload + mapOf("properties" to emptyMap<String, Any?>(), "required" to emptyList<String>())
        return manifest.copyWith(defs = manifest.defs + (key to changed))
    }

    @Test
    fun `a generated polymorphic schema should be an anyOf of flat subtype definitions with x-wow-type-id`() {
        manifest.defs.toString().assert().doesNotContain("allOf")
        val choice = SchemaIntrospectorFixtures.defOf(manifest, Choice::class.java)
        choice["x-wow-type-id"].assert().isEqualTo(mapOf("property" to "kind"))
        (choice["anyOf"] as List<*>).size.assert().isEqualTo(2)
    }

    @Test
    fun `a polymorphic schema compared with itself should be no change, recursive subtypes included`() {
        ManifestCompatibility.compare(manifest, manifest).changes.assert().isEmpty()
    }

    @Test
    fun `a breaking change behind an allOf member's reference should break, nested polymorphism included`() {
        val report = ManifestCompatibility.compare(manifest, withoutSecret())
        // Payload is read by the first subtype and by the leaf of the second's nested polymorphic class.
        report.breaking.map { it.path }.assert().containsExactlyInAnyOrder(
            "contexts[poly].aggregates[choice].state.choice.anyOf[0]",
            "contexts[poly].aggregates[choice].state.choice.anyOf[1]",
        )
        report.breaking.map { it.description }.assert().allMatch { it.startsWith("alternative no longer accepted") }
    }

    @Test
    fun `an additive change inside a polymorphic state's subtype should be reported at its alternative's index`() {
        val key = SchemaIntrospectorFixtures.keyOf(manifest, Payload::class.java)

        @Suppress("UNCHECKED_CAST")
        val payload = manifest.defs.getValue(key) as Map<String, Any?>

        @Suppress("UNCHECKED_CAST")
        val properties = payload["properties"] as Map<String, Any?>
        val withNote = payload + mapOf("properties" to (properties + ("note" to mapOf("type" to "string"))))
        val updated = manifest.copyWith(defs = manifest.defs + (key to withNote))
        val report = ManifestCompatibility.compare(manifest, updated)
        report.breaking.assert().isEmpty()
        val choice = "contexts[poly].aggregates[choice].state.choice"
        report.changes.map { it.toString() }.assert().containsExactlyInAnyOrder(
            "ADDITIVE $choice.anyOf[0].payload.note: optional field added: ${snapshotsStay(2)}",
            "ADDITIVE $choice.anyOf[1].inner.anyOf[0].payload.note: optional field added: ${snapshotsStay(2)}",
        )
    }

    @Test
    fun `a change to a recursive subtype's definition should break`() {
        val key = manifest.defs.keys.single { it.endsWith(".Node") }

        @Suppress("UNCHECKED_CAST")
        val node = manifest.defs.getValue(key) as Map<String, Any?>
        val properties = node["properties"] as Map<*, *>
        properties.keys.assert().containsExactlyInAnyOrder("children", "type")
        val changed = node + mapOf(
            "properties" to mapOf("type" to properties["type"]),
            "required" to listOf("type"),
        )
        // The node's single definition carries both its fields and its discriminator: removing children breaks.
        ManifestCompatibility.compare(manifest, manifest.copyWith(defs = manifest.defs + (key to changed)))
            .breaking.map { it.path }.assert()
            .containsExactly("contexts[poly].aggregates[choice].state.choice.anyOf[1]")
    }

    @Test
    fun `a stable patch should refuse to record a baseline that breaks a polymorphic schema`() {
        val baselineFile = File(directory, "baseline.json")
        val currentFile = File(directory, "current.json")
        val reportFile = File(directory, "report.txt")
        Baseline.of(manifest, 10).write(baselineFile)
        ManifestJson.write(withoutSecret(), currentFile)
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(currentFile, baselineFile, false, reportFile, "poly")
        }.message.assert().contains("refuses to record", "state.choice.anyOf[0]")
        Baseline.read(baselineFile).manifest.defs.assert().isEqualTo(manifest.defs)
    }

    data class Required(val choice: Choice)

    data class Optional(val choice: Choice? = null)

    @Test
    fun `a polymorphic command field made optional should not be a breaking change`() {
        // victools writes it anyOf [null, the polymorphic definition], an anyOf of its subtypes: read as those and null,
        // it accepts every body the field did (#6843).
        val introspected = SchemaIntrospector(javaClass.classLoader).complete(
            Manifest(
                service = ServiceInfo("poly-service", "10.0.1"),
                contexts = listOf(
                    ContextManifest(
                        "poly",
                        aggregates = listOf(
                            AggregateManifest(
                                "choice",
                                state = StateManifest(Manifest.schemaRef(State::class.java.name)),
                                commands = listOf(
                                    CommandManifest("Required", schema = Manifest.schemaRef(Required::class.java.name)),
                                    CommandManifest("Optional", schema = Manifest.schemaRef(Optional::class.java.name)),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
        fun commandOf(schema: Class<*>) = introspected.copyWith(
            defs = introspected.defs + ("poly.Command" to SchemaIntrospectorFixtures.defOf(introspected, schema)),
            contexts = introspected.contexts.map { context ->
                context.copyWith(
                    aggregates = context.aggregates.map { aggregate ->
                        aggregate.copyWith(
                            commands = listOf(CommandManifest("Command", schema = Manifest.schemaRef("poly.Command")))
                        )
                    },
                )
            },
        )
        ManifestCompatibility.compare(commandOf(Required::class.java), commandOf(Optional::class.java)).changes
            .filter { it.kind == ChangeKind.BREAKING }.assert().isEmpty()
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
    @JsonSubTypes(
        JsonSubTypes.Type(TupleChoice.First::class, name = "first"),
        JsonSubTypes.Type(TupleChoice.Second::class, name = "second"),
    )
    sealed interface TupleChoice {
        data class First(val payload: Payload) : TupleChoice

        data class Second(val children: List<TupleChoice>) : TupleChoice
    }

    class TupleState {
        var choice: TupleChoice = TupleChoice.First(Payload("secret"))
        var other: Payload = Payload("other")
    }

    @Test
    fun `a WRAPPER_ARRAY polymorphic schema should compare tuple positions recursively and follow refs`() {
        val introspected = SchemaIntrospector(javaClass.classLoader).complete(
            Manifest(
                service = ServiceInfo("tuple-service", "10.0.1"),
                contexts = listOf(
                    ContextManifest(
                        "poly",
                        aggregates = listOf(
                            AggregateManifest(
                                "tuple",
                                state = StateManifest(Manifest.schemaRef(TupleState::class.java.name)),
                                queries = listOf(QueryManifest("snapshot")),
                            ),
                        ),
                    ),
                ),
            ),
        )
        ManifestCompatibility.compare(introspected, introspected).changes.assert().isEmpty()
        // Removing Payload.secret breaks through the WRAPPER_ARRAY tuple's position 1 (following any $ref).
        val key = SchemaIntrospectorFixtures.keyOf(introspected, Payload::class.java)

        @Suppress("UNCHECKED_CAST")
        val payload = introspected.defs.getValue(key) as Map<String, Any?>
        val broken = introspected.copyWith(
            defs = introspected.defs + (
                key to (payload + mapOf("properties" to emptyMap<String, Any?>(), "required" to emptyList<String>()))
                ),
        )
        ManifestCompatibility.compare(introspected, broken).breaking.map { it.path }.assert()
            .containsExactlyInAnyOrder(
                "contexts[poly].aggregates[tuple].state.choice.anyOf[0]",
                "contexts[poly].aggregates[tuple].state.other.secret",
            )
    }
}
