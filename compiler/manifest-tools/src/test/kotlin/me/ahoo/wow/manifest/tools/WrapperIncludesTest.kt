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

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Path

/** A sealed type Jackson writes as `[type id, value]`: the query module's fixture (`wrapper-array-state.defs.json`). */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
sealed interface ArrayShape {
    data class Pin(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) val code: String) : ArrayShape

    data class Note(val text: String) : ArrayShape
}

data class ArrayShapes(val main: ArrayShape, val shapes: List<ArrayShape>)

/** A sealed type Jackson writes as `{type id: value}`, its ids its nested classes' names (`ObjectShape$Pin`). */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
sealed interface ObjectShape {
    data class Pin(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) val code: String) : ObjectShape

    data class Note(val text: String) : ObjectShape
}

data class ObjectShapes(val main: ObjectShape)

/** The same, its ids names a query path takes: the query module's fixture (`wrapper-object-state.defs.json`). */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
sealed interface NamedObjectShape {
    @JsonTypeName("pin")
    data class Pin(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) val code: String) : NamedObjectShape

    @JsonTypeName("note")
    data class Note(val text: String) : NamedObjectShape
}

data class NamedObjectShapes(val main: NamedObjectShape, val shapes: List<NamedObjectShape>)

/** Ids no query path takes, over nothing sensitive. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
sealed interface PlainObjectShape {
    data class Box(val size: Int) : PlainObjectShape

    data class Tag(val text: String) : PlainObjectShape
}

data class PlainObjectShapes(val main: PlainObjectShape)

/** A sensitive property under a name no query path takes. */
data class SpacedName(@JsonProperty("pin code") @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val pinCode: String)

data class PlainState(val sku: String)

/**
 * The include styles of a type id that hold a `@Sensitive` value, as the build settles them (#7401): `WRAPPER_ARRAY`
 * is described as Jackson writes it (`prefixItems`), which the query reader reads; a `WRAPPER_OBJECT` type id, and any
 * property name, that no query path can take fails the generation when it holds a sensitive value, naming where,
 * instead of every masked read of its payload.
 */
class WrapperIncludesTest {
    private val mapper = jacksonObjectMapper()

    private fun complete(fragment: Manifest): Manifest = SchemaIntrospector(javaClass.classLoader).complete(fragment)

    /** [defs], or the snapshot of [name] rewritten from them when the build asks (`-Dwow-test.snapshot.update=true`). */
    private fun assertSnapshot(defs: Map<String, Any?>, name: String) {
        val snapshot = Path.of("src", "test", "resources", "query-keywords", name)
        if (System.getProperty("wow-test.snapshot.update").equals("true", ignoreCase = true)) {
            snapshot.toFile().writeText(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(defs) + "\n")
        }
        defs.assert().isEqualTo(mapper.readValue(snapshot.toFile(), Map::class.java))
    }

    @Test
    fun `a WRAPPER_ARRAY type is described as the array Jackson writes, the query module's snapshot`() {
        val defs = complete(stateFragment(ArrayShapes::class.java)).defs
        val main = Polymorphs.property(defs, ArrayShapes::class.java, "main")
        val pin = Polymorphs.alternatives(defs, main).single { "Pin" in it.toString() }
        pin["type"].assert().isEqualTo("array")
        val (id, value) = (pin["prefixItems"] as List<*>).map { it as Map<*, *> }
        val written = StateJson.mapper.readTree(
            StateJson.mapper.writeValueAsString(ArrayShape.Pin("1234") as ArrayShape)
        )
        written.toString().assert().isEqualTo("""["ArrayShape${'$'}Pin",{"code":"1234"}]""")
        id["const"].assert().isEqualTo(written[0].asString())
        ((value["properties"] as Map<*, *>)["code"] as Map<*, *>)["x-wow-sensitive"].assert()
            .isEqualTo(mapOf("level" to "confidential"))
        assertSnapshot(defs, "wrapper-array-state.defs.json")
    }

    @Test
    fun `a WRAPPER_OBJECT type id no query path takes, over a sensitive value, fails the generation naming where`() {
        val message = assertThrows<IllegalStateException> { complete(stateFragment(ObjectShapes::class.java)) }.message
        message.assert().contains("shop.plan state: state.main[\"ObjectShape\$Pin\"]", "@JsonTypeName")
            .doesNotContain("ObjectShape\$Note")
    }

    @Test
    fun `a WRAPPER_OBJECT type id a query path takes is described as Jackson writes it, the query module's snapshot`() {
        val defs = complete(stateFragment(NamedObjectShapes::class.java)).defs
        StateJson.mapper.writeValueAsString(NamedObjectShape.Pin("1234") as NamedObjectShape).assert()
            .isEqualTo("""{"pin":{"code":"1234"}}""")
        assertSnapshot(defs, "wrapper-object-state.defs.json")
    }

    @Test
    fun `a WRAPPER_OBJECT type id no query path takes, over nothing sensitive, is generated`() {
        val defs = complete(stateFragment(PlainObjectShapes::class.java)).defs
        defs.keys.assert().contains("shop.plan")
    }

    @Test
    fun `a sensitive property no query path names fails the generation, in a state, an event or a command`() {
        assertThrows<IllegalStateException> { complete(stateFragment(SpacedName::class.java)) }.message.assert()
            .contains("shop.plan state: state[\"pin code\"]")
        val held = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            "plan",
                            state = StateManifest(schemaRef(PlainState::class.java.name)),
                            commands = listOf(CommandManifest("Set", schema = schemaRef(SpacedName::class.java.name))),
                            events = listOf(EventManifest("Changed", schema = schemaRef(SpacedName::class.java.name))),
                        ),
                    ),
                ),
            ),
        )
        assertThrows<IllegalStateException> { complete(held) }.message.assert()
            .contains("shop.plan event Changed: body[\"pin code\"]", "shop.plan command Set: body[\"pin code\"]")
            .doesNotContain("shop.plan state")
    }
}
