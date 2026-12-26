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

import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode

data class UspAddr(val city: String)

interface UspHasUnwrappedAddr {
    @get:JsonUnwrapped
    val addr: UspAddr
}

interface UspHasPrefixedAddr {
    @get:JsonUnwrapped(prefix = "home_", suffix = "_v1")
    val addr: UspAddr
}

open class UspBasePlainAddr {
    open val addr: UspAddr get() = UspAddr("base")
}

class UspSubInheritsPlainBase(val id: String) : UspBasePlainAddr(), UspHasUnwrappedAddr

class UspSubPrefixedPlainBase(val id: String) : UspBasePlainAddr(), UspHasPrefixedAddr

class UspSubDisabledUnwrap(val id: String) : UspHasUnwrappedAddr {
    @get:JsonUnwrapped(enabled = false)
    override val addr: UspAddr get() = UspAddr("nested")
}

class UspSubFieldAndInterfaceSamePrefix(
    val id: String,
    @field:JsonUnwrapped(prefix = "home_", suffix = "_v1")
    override val addr: UspAddr,
) : UspHasPrefixedAddr

class UspSubFieldAndInterfaceDifferentPrefix(
    val id: String,
    @field:JsonUnwrapped(prefix = "field_")
    override val addr: UspAddr,
) : UspHasPrefixedAddr

class UspSubFieldUnwrappedGetterDisabled(
    val id: String,
    @field:JsonUnwrapped
    @get:JsonUnwrapped(enabled = false)
    val addr: UspAddr,
)

/**
 * Verifies superclass-vs-interface and field-vs-interface-getter precedence for `@JsonUnwrapped` against what
 * `StateJson` writes (#8862).
 */
class UnwrappedSupertypePrecedenceTest {
    @Suppress("UNCHECKED_CAST")
    private fun assertMatchesStateJson(sample: Any): Map<String, Any?> {
        val tree = StateJson.mapper.valueToTree<ObjectNode>(sample)
        val completed = SchemaIntrospector(javaClass.classLoader, models = WrittenModels())
            .complete(stateFragment(sample.javaClass))
        val def = defOf(completed, sample.javaClass)
        val props = (def["properties"] as Map<String, Any?>).keys +
            (def["allOf"] as? List<Map<String, Any?>>).orEmpty()
                .flatMap { (it["properties"] as? Map<String, Any?>).orEmpty().keys }
        props.assert().describedAs(sample.javaClass.simpleName).isEqualTo(tree.propertyNames().toSet())
        return def
    }

    @Test
    fun `unmarked superclass getter alongside JsonUnwrapped interface getter matches what StateJson writes`() {
        assertMatchesStateJson(UspSubInheritsPlainBase("s-1"))
        assertMatchesStateJson(UspSubPrefixedPlainBase("s-2"))
    }

    @Test
    fun `disabled JsonUnwrapped override stays nested as StateJson writes`() {
        val def = assertMatchesStateJson(UspSubDisabledUnwrap("s-3"))
        def["allOf"].assert().isNull()
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `field and inherited interface JsonUnwrapped deduplicate allOf and match StateJson effective prefix`() {
        val same = assertMatchesStateJson(UspSubFieldAndInterfaceSamePrefix("s-4", UspAddr("A")))
        (same["allOf"] as List<*>).assert().hasSize(1)

        // Differing field vs interface prefixes disagree between write (home_*_v1) and read (field_*): refused as a
        // state, and deduplicated with the written prefix on a write-only route response.
        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, models = WrittenModels())
                .complete(stateFragment(UspSubFieldAndInterfaceDifferentPrefix::class.java))
        }.message.orEmpty().assert().contains("home_*_v1", "field_*")

        val diff = assertResponseMatchesStateJson(UspSubFieldAndInterfaceDifferentPrefix("s-5", UspAddr("B")))
        (diff["allOf"] as List<*>).assert().hasSize(1)
    }

    @Test
    fun `field JsonUnwrapped overridden by disabled getter stays nested as StateJson writes`() {
        val def = assertResponseMatchesStateJson(UspSubFieldUnwrappedGetterDisabled("s-6", UspAddr("C")))
        def["allOf"].assert().isNull()
    }

    @Suppress("UNCHECKED_CAST")
    private fun assertResponseMatchesStateJson(sample: Any): Map<String, Any?> {
        val tree = StateJson.mapper.valueToTree<ObjectNode>(sample)
        val responseFragment = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    routes = listOf(
                        ServiceRouteManifest(
                            name = "resp",
                            route = RouteManifest("GET", "/resp"),
                            response = Manifest.refSchema(sample.javaClass.name),
                        ),
                    ),
                ),
            ),
        )
        val def = defOf(
            SchemaIntrospector(javaClass.classLoader, models = WrittenModels()).complete(responseFragment),
            sample.javaClass,
        )
        val props = (def["properties"] as Map<String, Any?>).keys +
            (def["allOf"] as? List<Map<String, Any?>>).orEmpty()
                .flatMap { (it["properties"] as? Map<String, Any?>).orEmpty().keys }
        props.assert().describedAs(sample.javaClass.simpleName).isEqualTo(tree.propertyNames().toSet())
        return def
    }
}
