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
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY
import com.fasterxml.jackson.annotation.JsonProperty.Access.READ_WRITE
import com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode

@JacksonAnnotationsInside
@JsonProperty(access = READ_ONLY)
@Target(AnnotationTarget.FIELD)
annotation class ReadOnlyBundle

class AccessReadFieldWriteGetterReadWriteSetter(val sku: String) {
    @field:JsonProperty(access = READ_ONLY)
    @get:JsonProperty(access = WRITE_ONLY)
    @set:JsonProperty(access = READ_WRITE)
    var pin: String = ""
}

class AccessReadOnlyFieldReadWriteSetter(val sku: String) {
    @field:JsonProperty(access = READ_ONLY)
    @set:JsonProperty(access = READ_WRITE)
    var pin: String = ""
}

class AccessReadOnlyParam(
    val sku: String,
    @param:JsonProperty(access = READ_ONLY) val pin: String = "fixed",
)

class AccessReadOnlySetter(val sku: String) {
    @set:JsonProperty(access = READ_ONLY)
    var pin: String = "fixed"
}

class AccessReadOnlyBundledField(val sku: String) {
    @field:ReadOnlyBundle
    var pin: String = "fixed"
}

class AccessJvmNameSplitWriteOnly(val sku: String) {
    @get:JvmName("getPin")
    @set:JvmName("setPin")
    @field:JsonProperty(access = WRITE_ONLY)
    var secret: String = ""
}

class AccessJvmNameSplitIgnoredWriteOnly(val sku: String) {
    @get:JvmName("getPin")
    @get:JsonIgnore
    @set:JvmName("setPin")
    @field:JsonProperty(access = WRITE_ONLY)
    var secret: String = ""
}

class AccessInternalWriteOnly(
    val sku: String,
    @param:JsonProperty(access = WRITE_ONLY) internal val pin: String,
)

class AccessComputedWriteOnlySetter(val sku: String) {
    private var backing: String = ""

    @get:JsonProperty(access = READ_WRITE)
    val pin: String
        get() = backing

    @JsonProperty(access = WRITE_ONLY)
    fun setPin(value: String) {
        backing = value
    }
}

class AccessComputedWriteOnlyCreator(
    val sku: String,
    @JsonProperty(access = WRITE_ONLY) pin: String,
) {
    private val backing: String = pin

    @get:JsonProperty(access = READ_WRITE)
    val pin: String
        get() = backing
}

/**
 * Verifies #7852: field `readOnly` follows Wow's JSON reading/writing rather than victools' annotation-only check,
 * and untaken `WRITE_ONLY` marks on split Kotlin getters and computed properties stop the generation.
 */
class ReadAndWriteOnlyAccessTest {
    private fun propertySchema(type: Class<*>, name: String): Map<*, *> {
        val completed = SchemaIntrospector(javaClass.classLoader).complete(stateFragment(type))
        val properties = defOf(completed, type)["properties"] as Map<*, *>
        return properties[name] as Map<*, *>
    }

    @Test
    fun `conflicting READ_ONLY field with WRITE_ONLY getter and READ_WRITE setter is writeOnly only, never both`() {
        val body = """{"sku":"s","pin":"p"}"""
        val read = WowJson.mapper.readValue(body, AccessReadFieldWriteGetterReadWriteSetter::class.java)
        read.pin.assert().isEqualTo("p")
        WowJson.mapper.valueToTree<JsonNode>(read).has("pin").assert().isFalse()

        val schema = propertySchema(AccessReadFieldWriteGetterReadWriteSetter::class.java, "pin")
        schema["writeOnly"].assert().isEqualTo(true)
        schema.containsKey("readOnly").assert().isFalse()
    }

    @Test
    fun `READ_ONLY field with READ_WRITE setter is read and written so schema omits readOnly`() {
        val read = WowJson.mapper.readValue("""{"sku":"s","pin":"p"}""", AccessReadOnlyFieldReadWriteSetter::class.java)
        read.pin.assert().isEqualTo("p")
        WowJson.mapper.valueToTree<JsonNode>(read).get("pin").asString().assert().isEqualTo("p")

        val schema = propertySchema(AccessReadOnlyFieldReadWriteSetter::class.java, "pin")
        schema.containsKey("readOnly").assert().isFalse()
        schema.containsKey("writeOnly").assert().isFalse()
    }

    @Test
    fun `properties Jackson writes and does not read are marked readOnly regardless of mark site`() {
        listOf(
            AccessReadOnlyParam::class.java,
            AccessReadOnlySetter::class.java,
            AccessReadOnlyBundledField::class.java,
        ).forEach { type ->
            val read = WowJson.mapper.readValue("""{"sku":"s","pin":"incoming"}""", type)
            WowJson.mapper.valueToTree<JsonNode>(read).get("pin").asString().assert().describedAs(type.name)
                .isEqualTo("fixed")

            val schema = propertySchema(type, "pin")
            schema["readOnly"].assert().describedAs(type.name).isEqualTo(true)
            schema.containsKey("writeOnly").assert().describedAs(type.name).isFalse()
        }
    }

    @Test
    fun `WRITE_ONLY field written under another wire name through a split Kotlin getter stops the generation`() {
        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader).complete(stateFragment(AccessJvmNameSplitWriteOnly::class.java))
        }.hasMessageContaining(
            "Write-only marks Wow's JSON does not take:",
            "${AccessJvmNameSplitWriteOnly::class.java.name}.secret",
            "while Wow's JSON writes it as 'pin'",
        )

        val ignoredSplit = propertySchema(AccessJvmNameSplitIgnoredWriteOnly::class.java, "secret")
        ignoredSplit["writeOnly"].assert().isEqualTo(true)
        ignoredSplit.containsKey("readOnly").assert().isFalse()

        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader).complete(stateFragment(AccessInternalWriteOnly::class.java))
        }.hasMessageContaining(
            "Write-only marks Wow's JSON does not take:",
            "${AccessInternalWriteOnly::class.java.name}.pin",
            "while Wow's JSON writes it as 'pin\$",
        )
    }

    @Test
    fun `untaken WRITE_ONLY marks on computed properties stop the generation`() {
        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader)
                .complete(stateFragment(AccessComputedWriteOnlySetter::class.java))
        }.hasMessageContaining(
            "Write-only marks Wow's JSON does not take:",
            "${AccessComputedWriteOnlySetter::class.java.name}.pin",
            "setPin",
        )

        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader)
                .complete(stateFragment(AccessComputedWriteOnlyCreator::class.java))
        }.hasMessageContaining(
            "Write-only marks Wow's JSON does not take:",
            "${AccessComputedWriteOnlyCreator::class.java.name}.pin",
            "parameter 1 of the constructor",
        )
    }
}
