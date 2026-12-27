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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Holds [me.ahoo.wow.manifest.tools.model.KotlinMembers.gettersOf] and Java record component annotation handling
 * across explicit accessors, component-site annotations, bean-style getters/interfaces, generic bridges, `@JsonValue`
 * value records, and `@JsonKey` map-key records.
 */
class JavaRecordAccessorKeywordsTest {
    private val defaultMask = mapOf("keepPrefix" to 0, "keepSuffix" to 0)

    @Test
    fun `explicit Java record accessors carry direct, meta-annotated, temporal, description, default, and renamed keywords`() {
        val properties = propertiesOf(JavaRecordAccessorFixtures.ExplicitAccessorRecord::class.java)
        properties.getValue("pin")["x-wow-sensitive"].assert().isEqualTo(mapOf("level" to "display"))
        properties.getValue("pin")["x-wow-mask"].assert().isEqualTo(defaultMask)
        properties.getValue("secretCode")["x-wow-sensitive"].assert().isEqualTo(mapOf("level" to "confidential"))
        properties.getValue("secretCode")["x-wow-mask"].assert().isEqualTo(defaultMask)
        properties.getValue("createdAt")["x-wow-temporal"].assert().isEqualTo(mapOf("unit" to "seconds"))
        properties.getValue("note")["description"].assert().isEqualTo("plain note")
        properties.getValue("status")["default"].assert().isEqualTo("open")
        properties.getValue("renamed_pin")["x-wow-sensitive"].assert().isEqualTo(mapOf("level" to "confidential"))
        properties.getValue("renamed_pin")["x-wow-mask"].assert().isEqualTo(defaultMask)
    }

    @Test
    fun `component-annotated Java record does not duplicate semantic or index annotations copied to field and accessor`() {
        val schema = schemaOf(JavaRecordAccessorFixtures.ComponentAnnotatedRecord::class.java)

        @Suppress("UNCHECKED_CAST")
        val properties = schema.getValue("properties") as Map<String, Map<String, Any?>>
        properties.getValue("createdAt")["x-wow-temporal"].assert().isEqualTo(mapOf("unit" to "seconds"))
        properties.getValue("rate")["x-wow-decimal"].assert().isEqualTo(mapOf("scale" to 2))
        properties.getValue("total")["x-wow-money"].assert().isEqualTo(mapOf("currency" to "CNY", "scale" to 2))
        properties.getValue("timeout")["x-wow-duration"].assert().isEqualTo(mapOf("unit" to "seconds"))
        properties.getValue("buyerId")["x-wow-reference"].assert().isEqualTo(mapOf("aggregate" to "member"))
        properties.getValue("body")["x-wow-alias"].assert().isEqualTo(listOf("state.remark"))
        properties.getValue("body")["x-wow-text"].assert().isEqualTo(emptyMap<String, Any?>())
        properties.getValue("email")["x-wow-sensitive"].assert().isEqualTo(mapOf("level" to "display"))
        properties.getValue("email")["x-wow-mask"].assert().isEqualTo(defaultMask)

        @Suppress("UNCHECKED_CAST")
        val indexes = (schema["x-wow-index"] as List<Map<String, Any?>>).map { it["name"] }
        indexes.assert().containsExactlyInAnyOrder("idx_code", "idx_code_alt")
    }

    @Test
    fun `Java record components inherit query annotations from implemented interface accessors including generic bridges`() {
        val inherited = propertiesOf(JavaRecordAccessorFixtures.InheritedAccessorRecord::class.java)
        inherited.getValue("token")["x-wow-sensitive"].assert().isEqualTo(mapOf("level" to "confidential"))
        inherited.getValue("token")["x-wow-mask"].assert().isEqualTo(defaultMask)
        inherited.getValue("updatedAt")["x-wow-temporal"].assert().isEqualTo(mapOf("unit" to "seconds"))

        val generic = propertiesOf(JavaRecordAccessorFixtures.GenericInheritedRecord::class.java)
        generic.getValue("secret")["x-wow-sensitive"].assert().isEqualTo(mapOf("level" to "confidential"))
        generic.getValue("secret")["x-wow-mask"].assert().isEqualTo(defaultMask)
    }

    @Test
    fun `Java record explicit accessor cannot loosen an implemented interface sensitivity level`() {
        val error = assertThrows<IllegalStateException> {
            propertiesOf(JavaRecordAccessorFixtures.LoosenedAccessorRecord::class.java)
        }
        error.message.orEmpty().assert().contains("an overridden member's sensitivity holds")
    }

    @Test
    fun `Java record with JavaBean getters preserves both inherited bean-interface and direct bean-getter annotations`() {
        val properties = propertiesOf(JavaRecordAccessorFixtures.BeanInterfaceRecord::class.java)
        properties.getValue("accessKeySecret")["x-wow-sensitive"].assert().isEqualTo(mapOf("level" to "confidential"))
        properties.getValue("accessKeySecret")["x-wow-mask"].assert().isEqualTo(defaultMask)
        properties.getValue("createdAt")["x-wow-temporal"].assert().isEqualTo(mapOf("unit" to "seconds"))
        properties.getValue("label")["description"].assert().isEqualTo("inherited bean description")
        properties.getValue("directBeanSecret")["x-wow-sensitive"].assert().isEqualTo(mapOf("level" to "display"))
        properties.getValue("directBeanSecret")["x-wow-mask"].assert().isEqualTo(defaultMask)
        properties.getValue("directBeanSecret")["description"].assert().isEqualTo("direct bean description")
    }

    @Test
    fun `Java record with @JsonValue and @Sensitive on its component or interface accessor is preserved`() {
        val properties = propertiesOf(JavaRecordAccessorFixtures.HolderOfJsonValueRecord::class.java)
        properties.getValue("iban")["x-wow-sensitive"].assert().isEqualTo(mapOf("level" to "display"))
        properties.getValue("iban")["x-wow-mask"].assert().isEqualTo(defaultMask)
        properties.getValue("custom")["x-wow-sensitive"].assert().isEqualTo(mapOf("level" to "confidential"))
        properties.getValue("custom")["x-wow-mask"].assert().isEqualTo(defaultMask)
        properties.getValue("inheritedValue")["x-wow-sensitive"].assert().isEqualTo(mapOf("level" to "confidential"))
        properties.getValue("inheritedValue")["x-wow-mask"].assert().isEqualTo(defaultMask)
    }

    @Test
    fun `Java record with differing semantic annotations on component and explicit accessor is refused`() {
        val error = assertThrows<IllegalStateException> {
            propertiesOf(JavaRecordAccessorFixtures.ConflictingTemporalRecord::class.java)
        }
        error.message.orEmpty().assert().contains("A field has one semantic type")
    }

    @Test
    fun `Java record map key with @Sensitive on its explicit @JsonKey accessor is refused`() {
        val error = assertThrows<IllegalStateException> {
            propertiesOf(JavaRecordAccessorFixtures.MapKeyedBySensitiveRecord::class.java)
        }
        error.message.orEmpty().assert().contains("whose @JsonKey member")
        error.message.orEmpty().assert().contains("is sensitive")
    }

    private fun schemaOf(type: Class<*>): Map<String, Any?> {
        val completed = SchemaIntrospector(type.classLoader).complete(QueryKeywordsTest.fragment(type))
        return SchemaIntrospectorFixtures.defOf(completed, type)
    }

    @Suppress("UNCHECKED_CAST")
    private fun propertiesOf(type: Class<*>): Map<String, Map<String, Any?>> {
        val completed = SchemaIntrospector(type.classLoader).complete(QueryKeywordsTest.fragment(type))
        val raw = SchemaIntrospectorFixtures.defOf(
            completed,
            type
        ).getValue("properties") as Map<String, Map<String, Any?>>
        return raw.mapValues { (_, schema) ->
            val ref = (schema["\$ref"] as? String)
                ?: (schema["anyOf"] as? List<*>)?.filterIsInstance<Map<*, *>>()
                    ?.singleOrNull { it["type"] != "null" }?.get("\$ref") as? String
                ?: return@mapValues schema
            val target = completed.defs.getValue(me.ahoo.wow.manifest.Manifest.schemaKey(ref)) as Map<String, Any?>
            target + (schema - "\$ref" - "anyOf")
        }
    }
}
