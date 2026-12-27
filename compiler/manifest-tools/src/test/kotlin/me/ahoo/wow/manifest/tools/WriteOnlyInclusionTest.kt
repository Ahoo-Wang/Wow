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

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.commandFragment
import me.ahoo.wow.manifest.tools.model.DescribedMember
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.WrittenNode
import me.ahoo.wow.manifest.tools.model.WrittenNode.Suppressed
import me.ahoo.wow.manifest.tools.schema.Requiredness
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.CommandBodyJson
import org.junit.jupiter.api.Test
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize

/** A command whose class body gives its write-only values, each with an `@JsonInclude` of its own, but [note]. */
class WiOwnMarks(val id: String) {
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    var pin: String = ""

    @get:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @get:JsonInclude(JsonInclude.Include.NON_EMPTY)
    var tags: List<String> = emptyList()

    @JsonProperty("door_code", access = JsonProperty.Access.WRITE_ONLY)
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    var doorCode: String = ""

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    var note: String = ""
}

/** A command whose class leaves out every empty value, but that of [kept], which says otherwise of its own. */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
class WiClassMark(val id: String) {
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    var pin: String = ""

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @JsonInclude(JsonInclude.Include.ALWAYS)
    var kept: String = ""
}

/** A command that holds one with write-only values. */
class WiHolder(val id: String, val card: WiOwnMarks)

/** A command whose write-only map is always in its body, but its null values. */
class WiContentMark(val id: String) {
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @JsonInclude(content = JsonInclude.Include.NON_NULL)
    var labels: Map<String, String?> = emptyMap()
}

/**
 * The request of a service's route with a deserializer of its own, whose write-only property a body leaves out when
 * empty. No command is read so: the build refuses one, whose schema it cannot hold against what reads it.
 */
@JsonDeserialize(using = WiCustomReaderDeserializer::class)
class WiCustomReader(val id: String) {
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    var pin: String = ""

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    var note: String = ""
}

class WiCustomReaderDeserializer : ValueDeserializer<WiCustomReader>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): WiCustomReader {
        val node: JsonNode = ctxt.readTree(p)
        return WiCustomReader(node.get("id").asString()).apply {
            node.get("pin")?.asString()?.let { pin = it }
            node.get("note")?.asString()?.let { note = it }
        }
    }
}

/**
 * A write-only property is written by the mapper that sends a command alone ([CommandBodyJson]), so what the model says
 * it is left out for, and whether the schema requires it, are that writer's answer (#8862): by the property's own
 * `@JsonInclude`, on its field or its getter, else by its class's.
 */
class WriteOnlyInclusionTest {
    private fun schemaOf(command: Class<*>): Map<*, *> {
        val completed = SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels())
            .complete(commandFragment(command))
        return SchemaIntrospectorFixtures.defOf(completed, command)
    }

    private fun requiredOf(schema: Map<*, *>): Set<String> = (schema["required"] as List<*>).map { "$it" }.toSet()

    private fun writeOnlyOf(schema: Map<*, *>): Set<String> = (schema["properties"] as Map<*, *>)
        .filterValues { (it as? Map<*, *>)?.get("writeOnly") == true }.keys.map { "$it" }.toSet()

    private fun objectOf(type: Class<*>): WrittenNode.Object =
        WrittenModel.of(type).let { checkNotNull(it.objectOf(it.root)) }

    private fun suppressedOf(type: Class<*>): Map<String, Suppressed> =
        objectOf(type).properties.associate { it.name to it.suppressed }

    @Test
    fun `a command's schema should require what the body of its empty values holds, no more`() {
        val rows = listOf(
            WiOwnMarks("i") to setOf("id", "note"),
            WiClassMark("i") to setOf("id", "kept"),
        )
        rows.forEach { (body, required) ->
            val at = body.javaClass.simpleName
            requiredOf(schemaOf(body.javaClass)).assert().describedAs("the schema of $at").isEqualTo(required)
            CommandBodyJson.tree(body).propertyNames().toSet().assert().describedAs("the body of $at")
                .isEqualTo(required)
        }
    }

    @Test
    fun `a write-only property a body may leave out should stay described, write-only`() {
        writeOnlyOf(schemaOf(WiOwnMarks::class.java)).assert().isEqualTo(setOf("pin", "tags", "door_code", "note"))
        writeOnlyOf(schemaOf(WiClassMark::class.java)).assert().isEqualTo(setOf("pin", "kept"))
    }

    @Test
    fun `a value a command holds should require none of its write-only properties a body may leave out`() {
        val completed = SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels())
            .complete(commandFragment(WiHolder::class.java))
        val cardRef = (
            SchemaIntrospectorFixtures.defOf(
                completed,
                WiHolder::class.java
            )["properties"] as Map<*, *>
            )["card"] as Map<*, *>
        cardRef.containsKey("\$ref").assert().isTrue()
        val card = SchemaIntrospectorFixtures.defOf(completed, WiOwnMarks::class.java)
        requiredOf(card).assert().isEqualTo(setOf("id", "note"))
    }

    @Test
    fun `the model should say what a command's body leaves each write-only property out for`() {
        suppressedOf(WiOwnMarks::class.java).assert().isEqualTo(
            mapOf(
                "id" to Suppressed.NEVER,
                "pin" to Suppressed.EMPTY,
                "tags" to Suppressed.EMPTY,
                "door_code" to Suppressed.EMPTY,
                "note" to Suppressed.NEVER,
            ),
        )
        suppressedOf(WiClassMark::class.java).assert().isEqualTo(
            mapOf("id" to Suppressed.EMPTY, "pin" to Suppressed.EMPTY, "kept" to Suppressed.NEVER),
        )
        objectOf(WiOwnMarks::class.java).properties.filter { it.writeOnly }.map { it.name }.assert()
            .containsExactlyInAnyOrder("pin", "tags", "door_code", "note")
    }

    @Test
    fun `the model should say what a command's body leaves the values of a write-only map out for`() {
        val labels = checkNotNull(objectOf(WiContentMark::class.java).property("labels"))
        labels.writeOnly.assert().isTrue()
        labels.suppressed.assert().isEqualTo(Suppressed.NEVER)
        labels.contentSuppressed.assert().isEqualTo(Suppressed.NULL)
        requiredOf(schemaOf(WiContentMark::class.java)).assert().isEqualTo(setOf("id", "labels"))
    }

    private fun fieldOf(type: Class<*>, name: String): DescribedMember =
        DescribedMember.of(type, type.getDeclaredField(name), name)

    @Test
    fun `a service route request with a custom deserializer should not require a write-only property it may omit`() {
        val requiredness = Requiredness(WrittenModels())
        requiredness.required(fieldOf(WiCustomReader::class.java, "id")).assert().isTrue()
        requiredness.required(fieldOf(WiCustomReader::class.java, "pin")).assert().isFalse()
        requiredness.required(fieldOf(WiCustomReader::class.java, "note")).assert().isTrue()
        CommandBodyJson.tree(WiCustomReader("i")).propertyNames().toSet().assert().isEqualTo(setOf("id", "note"))
    }
}
