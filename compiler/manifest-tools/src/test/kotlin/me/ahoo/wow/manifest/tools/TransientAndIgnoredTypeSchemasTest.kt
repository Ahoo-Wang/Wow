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
import com.fasterxml.jackson.annotation.JsonIgnoreType
import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.codegen.StateFields
import me.ahoo.wow.manifest.tools.compat.SchemaReferences
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode

/**
 * State schema parity with [StateJson.mapper] for transient fields with public getters and `@JsonIgnoreType` classes
 * (#7961).
 */
class TransientAndIgnoredTypeSchemasTest {
    @JsonIgnoreType
    open class IgnoredSecret(val value: String = "s")

    class InheritedIgnoredSecret(value: String = "s") : IgnoredSecret(value)

    @JsonIgnoreType(false)
    class RestoredSecret(value: String = "r") : IgnoredSecret(value)

    @Target(AnnotationTarget.CLASS)
    @Retention(AnnotationRetention.RUNTIME)
    @JacksonAnnotationsInside
    @JsonIgnoreType
    annotation class SkipType

    @SkipType
    class BundledIgnoredSecret(val value: String = "b")

    @JsonIgnoreType(false)
    class ExplicitlyShown(val value: String = "v")

    class KotlinTransientSchemaState(val id: String = "i") {
        @Transient
        var note: String = "n"

        @Transient
        @get:JsonProperty("memo")
        var renamed: String = "m"

        // Read under the name its getter writes, as Kotlin's setter `setActive` is not (#9143).
        @Transient
        @set:JsonProperty("isActive")
        var isActive: Boolean = true

        // Members Wow's JSON leaves out are vals: a var it leaves out is in no snapshot, which the build refuses (#9181).
        @Transient
        @get:JsonIgnore
        val ignored: String = "x"

        @Suppress("UnusedPrivateProperty")
        @Transient
        private val secret: String = "s"

        @JvmField
        @Transient
        val cache: String = "c"

        @JvmField
        var open: String = "o"
    }

    /**
     * Holds its value in a property of its body: a constructor parameter of an ignored type is read, never written, and
     * a var of one is in no snapshot (#9181). Null, which Wow's JSON would write as `null` were the type not ignored.
     */
    class GenericHolder<T> {
        val held: T? = null
    }

    class IgnoredTypeSchemaState(val id: String = "i") {
        // Of ignored types, so vals: a var Wow's JSON leaves out is in no snapshot, which the build refuses (#9181).
        val secret: IgnoredSecret = IgnoredSecret()
        val nullableSecret: IgnoredSecret? = IgnoredSecret()
        val inherited: InheritedIgnoredSecret = InheritedIgnoredSecret()
        val bundled: BundledIgnoredSecret = BundledIgnoredSecret()
        val computedSecret: IgnoredSecret get() = IgnoredSecret()
        var holder: GenericHolder<IgnoredSecret> = GenericHolder()
        var restored: RestoredSecret = RestoredSecret()
        var shown: ExplicitlyShown = ExplicitlyShown()
        var listOfIgnored: List<IgnoredSecret> = listOf(IgnoredSecret())
    }

    private fun collectPaths(prefix: String, node: JsonNode): Set<String> = buildSet {
        if (!node.isObject) return@buildSet
        node.properties().forEach { (key, value) ->
            val path = "$prefix.$key"
            add(path)
            if (value.isObject) addAll(collectPaths(path, value))
        }
    }

    private fun schemaPaths(state: Class<*>): List<String> {
        val completed = SchemaIntrospector(javaClass.classLoader)
            .complete(SchemaIntrospectorFixtures.stateFragment(state))
        SchemaReferences.check(completed, "${state.simpleName}.json")
        return StateFields.of(
            completed.contexts.single().aggregates.single().state.schema,
            completed.defs
        ).map { it.path }
    }

    @Test
    fun `transient field written through its public getter is described in the state schema`() {
        val written = collectPaths("state", StateJson.mapper.valueToTree(KotlinTransientSchemaState()))
        written.assert().containsExactlyInAnyOrder(
            "state.id",
            "state.note",
            "state.memo",
            "state.isActive",
            "state.open",
        )

        val paths = schemaPaths(KotlinTransientSchemaState::class.java)
        paths.assert().containsExactlyInAnyOrder(
            "state.id",
            "state.note",
            "state.memo",
            "state.isActive",
            "state.open",
        )
        paths.assert().doesNotContain("state.cache", "state.ignored", "state.secret", "state.renamed", "state.active")
    }

    @Test
    fun `Java private transient field with public getter is described while public transient field without getter is omitted`() {
        val state = JavaTransientSchemaState()
        val written = collectPaths("state", StateJson.mapper.valueToTree(state))
        written.assert().containsExactlyInAnyOrder("state.id", "state.note")

        val paths = schemaPaths(JavaTransientSchemaState::class.java)
        paths.assert().containsExactlyInAnyOrder("state.id", "state.note")
        paths.assert().doesNotContain("state.cache")
    }

    @Test
    fun `properties of JsonIgnoreType classes are omitted from the state schema while false and list elements stay`() {
        val state = IgnoredTypeSchemaState()
        val written = collectPaths("state", StateJson.mapper.valueToTree(state))
        written.assert().containsExactlyInAnyOrder(
            "state.id",
            "state.holder",
            "state.restored",
            "state.restored.value",
            "state.shown",
            "state.shown.value",
            "state.listOfIgnored",
        )

        val paths = schemaPaths(IgnoredTypeSchemaState::class.java)
        paths.assert().containsExactlyInAnyOrder(
            "state.id",
            "state.holder",
            "state.restored",
            "state.restored.value",
            "state.shown",
            "state.shown.value",
            "state.listOfIgnored",
            "state.listOfIgnored.value",
        )
        paths.assert().doesNotContain(
            "state.secret",
            "state.secret.value",
            "state.nullableSecret",
            "state.nullableSecret.value",
            "state.inherited",
            "state.inherited.value",
            "state.bundled",
            "state.bundled.value",
            "state.computedSecret",
            "state.computedSecret.value",
            "state.holder.held",
            "state.holder.held.value",
        )
    }
}
