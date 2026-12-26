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

import com.fasterxml.jackson.annotation.JsonFormat
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class UrAtomicInteger(val id: String, val value: AtomicInteger)

class UrAtomicLong(val id: String, val value: AtomicLong)

class UrAtomicBoolean(val id: String, val value: AtomicBoolean)

class UrMapEntry(val id: String, val value: Map.Entry<String, Int>)

class UrByteBuffer(val id: String, val value: ByteBuffer)

class UrIterator(val id: String, val value: Iterator<String>)

class UrInetAddress(val id: String, val value: InetAddress)

class UrDecimalAsString(
    val id: String,
    @field:JsonFormat(shape = JsonFormat.Shape.STRING)
    @param:tools.jackson.databind.annotation.JsonDeserialize(using = UrDecimalFromString::class)
    val value: BigDecimal,
)

class UrDecimalFromString : tools.jackson.databind.ValueDeserializer<BigDecimal>() {
    override fun deserialize(
        p: tools.jackson.core.JsonParser,
        ctxt: tools.jackson.databind.DeserializationContext,
    ): BigDecimal = BigDecimal(p.valueAsString)
}

class UrRadix(
    val id: String,
    @field:JsonFormat(shape = JsonFormat.Shape.STRING, radix = 16)
    @param:tools.jackson.databind.annotation.JsonDeserialize(using = UrLongFromString::class)
    val value: Long,
)

class UrLongFromString : tools.jackson.databind.ValueDeserializer<Long>() {
    override fun deserialize(
        p: tools.jackson.core.JsonParser,
        ctxt: tools.jackson.databind.DeserializationContext,
    ): Long = p.valueAsString.toLong(16)
}

class UrBinaryDoubles(val id: String, @field:JsonFormat(shape = JsonFormat.Shape.BINARY) val value: DoubleArray)

class UrBinaryFloats(val id: String, @field:JsonFormat(shape = JsonFormat.Shape.BINARY) val value: FloatArray)

class UrByteArray(val id: String, val value: ByteArray)

/**
 * The types and the serializers Jackson writes and reads that Wow describes by no scalar and no row (#10000): each is
 * refused with a text that names the way out, a schema declared for the property, and with it declared the class
 * builds with that schema.
 */
class UnrowedTypeRefusalsTest {
    private val rows: Map<Class<*>, String> = mapOf(
        UrAtomicInteger::class.java to """{"type":"integer","format":"int32"}""",
        UrAtomicLong::class.java to """{"type":"integer","format":"int64"}""",
        UrAtomicBoolean::class.java to """{"type":"boolean"}""",
        UrMapEntry::class.java to """{"type":"object","additionalProperties":{"type":"integer","format":"int32"}}""",
        UrByteBuffer::class.java to """{"type":"string","format":"byte"}""",
        UrInetAddress::class.java to """{"type":"string"}""",
        UrDecimalAsString::class.java to """{"type":"string"}""",
        UrRadix::class.java to """{"type":"string"}""",
        UrBinaryDoubles::class.java to """{"type":"string","format":"byte"}""",
        UrBinaryFloats::class.java to """{"type":"string","format":"byte"}""",
    )

    private fun valueOf(type: Class<*>, overrides: Map<String, String>): Any? {
        val manifest = SchemaIntrospector(javaClass.classLoader, overrides).complete(stateFragment(type))
        val properties = defOf(manifest, type)["properties"] as Map<*, *>
        return properties["value"]
    }

    @Test
    fun `each is refused with a text that names a declared schema, and builds with one (#10000)`() {
        rows.forEach { (type, schema) ->
            val refusal = assertThrows<IllegalStateException> { valueOf(type, emptyMap()) }
            refusal.message.assert().describedAs(type.simpleName).contains("schemaOverrides.put(")
            val declared = (valueOf(type, mapOf("${type.name}#value" to schema)) as Map<*, *>)
                .filterKeys { it != "x-wow-json-reader" }
            declared.assert().describedAs(type.simpleName)
                .isEqualTo(JsonMapper.builder().build().readValue(schema, Map::class.java))
        }
        // Iterator has no Jackson reader: refused on a state even with a declared schema, stands on a write-only response (#10389).
        val iterSchema = """{"type":"array","items":{"type":"string"}}"""
        val iterOverride = mapOf("${UrIterator::class.java.name}#value" to iterSchema)
        assertThrows<IllegalStateException> { valueOf(UrIterator::class.java, emptyMap()) }
            .message.assert().contains("schemaOverrides.put(")
        assertThrows<IllegalStateException> { valueOf(UrIterator::class.java, iterOverride) }
            .message.assert().contains("has no reader for", Iterator::class.java.name)
        val responseFragment = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    routes = listOf(
                        ServiceRouteManifest(
                            name = "iter",
                            route = RouteManifest("GET", "/iter"),
                            response = mapOf("\$ref" to schemaRef(UrIterator::class.java.name)),
                        ),
                    ),
                ),
            ),
        )
        val iterManifest = SchemaIntrospector(javaClass.classLoader, iterOverride).complete(responseFragment)
        (defOf(iterManifest, UrIterator::class.java)["properties"] as Map<*, *>)["value"].assert()
            .isEqualTo(JsonMapper.builder().build().readValue(iterSchema, Map::class.java))
    }

    @Test
    fun `a ByteArray member is described as the base64 string Jackson writes, not as an array (#10000)`() {
        valueOf(UrByteArray::class.java, emptyMap()).assert().isEqualTo(mapOf("type" to "string", "format" to "byte"))
    }
}
