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

import com.fasterxml.jackson.annotation.JsonKey
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.codegen.StateFields
import me.ahoo.wow.manifest.tools.schema.MapKeys
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JsonGenerator
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonSerialize

/** Regression tests for inherited map key serializers and query-field constant collisions (#9836). */
class ManifestToolsFixesTest {
    class CodedKeySerializer : ValueSerializer<Any>() {
        override fun serialize(value: Any, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeName(value.toString())
        }
    }

    @JsonSerialize(keyUsing = CodedKeySerializer::class)
    interface RootCoded

    interface SubCoded : RootCoded

    abstract class BaseCode : RootCoded

    class Sku : BaseCode()

    class DeepSku : SubCoded

    interface KeyedRoot {
        @JsonKey
        fun wireKey(): String
    }

    abstract class BaseKeyed : KeyedRoot

    class KeyedCode(private val raw: String) : BaseKeyed() {
        override fun wireKey(): String = raw
    }

    class PlainKey(val raw: String)

    @Test
    fun `MapKeys detects key serializers and JsonKey declared on inherited interfaces and superinterfaces (#9836)`() {
        MapKeys.isText(Sku::class.java).assert().isTrue()
        MapKeys.isText(DeepSku::class.java).assert().isTrue()
        MapKeys.isText(KeyedCode::class.java).assert().isTrue()
        MapKeys.stopOf(listOf(Sku::class.java, DeepSku::class.java, KeyedCode::class.java), emptyList()) { false }
            .assert().isNull()

        MapKeys.isText(PlainKey::class.java).assert().isFalse()
        MapKeys.stopOf(listOf(PlainKey::class.java), emptyList()) { false }
            .assert().isNotNull()
    }

    @Test
    fun `StateFields refuses two distinct state paths that collide on one query-field constant (#9836)`() {
        val colliding = mapOf<String, Any?>(
            "S" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "orderId" to mapOf("type" to "string"),
                    "order_id" to mapOf("type" to "string"),
                ),
            ),
        )
        assertThrows<IllegalStateException> { StateFields.of("#/\$defs/S", colliding) }
            .message.assert().contains("state.orderId", "state.order_id", "STATE__ORDER_ID")

        // The same path repeated across allOf branches is one field, not a collision.
        val sharedBranch = mapOf<String, Any?>(
            "S" to mapOf(
                "allOf" to listOf(
                    mapOf("type" to "object", "properties" to mapOf("orderId" to mapOf("type" to "string"))),
                    mapOf("type" to "object", "properties" to mapOf("orderId" to mapOf("type" to "string"))),
                ),
            ),
        )
        StateFields.of("#/\$defs/S", sharedBranch).map { it.path }.assert().containsExactly("state.orderId")
    }
}
