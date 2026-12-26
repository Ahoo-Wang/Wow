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
 * Holds [me.ahoo.wow.manifest.tools.schema.KotlinMembers.getterOf] to Java record component accessors so annotations
 * declared on explicit accessors or on implemented interface accessors are preserved in the Manifest schema.
 */
class JavaRecordAccessorKeywordsTest {
    @Test
    fun `explicit Java record accessors carry direct, meta-annotated, temporal, and description keywords`() {
        val properties = propertiesOf(JavaRecordAccessorFixtures.ExplicitAccessorRecord::class.java)
        properties.getValue("pin")["x-wow-sensitive"].assert().isEqualTo(mapOf("level" to "display"))
        properties.getValue("secretCode")["x-wow-sensitive"].assert().isEqualTo(mapOf("level" to "confidential"))
        properties.getValue("createdAt")["x-wow-temporal"].assert().isEqualTo(mapOf("unit" to "seconds"))
        properties.getValue("note")["description"].assert().isEqualTo("plain note")
    }

    @Test
    fun `Java record components inherit query annotations from implemented interface accessors`() {
        val properties = propertiesOf(JavaRecordAccessorFixtures.InheritedAccessorRecord::class.java)
        properties.getValue("token")["x-wow-sensitive"].assert().isEqualTo(mapOf("level" to "confidential"))
        properties.getValue("updatedAt")["x-wow-temporal"].assert().isEqualTo(mapOf("unit" to "seconds"))
    }

    @Test
    fun `Java record explicit accessor cannot loosen an implemented interface sensitivity level`() {
        val error = assertThrows<IllegalStateException> {
            propertiesOf(JavaRecordAccessorFixtures.LoosenedAccessorRecord::class.java)
        }
        error.message.orEmpty().assert().contains("an overridden member's sensitivity holds")
    }

    @Suppress("UNCHECKED_CAST")
    private fun propertiesOf(type: Class<*>): Map<String, Map<String, Any?>> {
        val completed = SchemaIntrospector(type.classLoader).complete(QueryKeywordsTest.fragment(type))
        val schema = SchemaIntrospectorFixtures.defOf(completed, type)
        return schema.getValue("properties") as Map<String, Map<String, Any?>>
    }
}
